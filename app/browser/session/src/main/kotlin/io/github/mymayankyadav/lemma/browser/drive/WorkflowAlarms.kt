package io.github.mymayankyadav.lemma.browser.drive

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import io.github.mymayankyadav.lemma.browser.drive.wake.*
import io.github.mymayankyadav.lemma.browser.drive.workflow.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** App-owned links always target MainActivity. No browser activity, approval or Lookup is started by a wake. */
interface WorkflowPhone {
    fun owner(): String?
    fun version(): Long
    fun open(route: String): PendingIntent
    fun publicRead(grant: String, recipe: String): Boolean
    /** True once Core confirms that this owner's run has ended. */
    fun stopRun(owner: String, task: String, run: String): Boolean
    /** True once Core confirms that this owner's whole task has ended. */
    fun stopTask(owner: String, task: String): Boolean
}

/** Single inexact process alarm. If Android drops the process, the next application start restores
 * the encrypted hints and records elapsed windows before attempting any continuation. */
object WorkflowAlarms {
    @Volatile private var installed: PhoneAlarms? = null

    @JvmStatic @Synchronized fun install(app: Application, phone: WorkflowPhone) {
        if (installed == null) installed = PhoneAlarms(app, phone).apply { attach() }
    }

    @JvmStatic fun sessionChanged() { installed?.sessionChanged() }

    internal fun sourceFor(owner: String) = installed?.sourceFor(owner)
    internal fun schedules(source: ScheduleSource, tickets: List<WakeTicket>) { installed?.supply(source, tickets) }
    internal fun withdraw(source: ScheduleSource) { installed?.withdraw(source) }
    internal fun cancel(owner: String, key: String) { installed?.cancel(owner, key) }
    internal fun refresh() { installed?.refresh() }
    /** Sends each Stop again that Core has not confirmed. It never opens, resumes or advances a run. */
    internal fun sendStops() { installed?.sendStops() }
    internal fun stopping(owner: String, run: String) = installed?.stopping(owner, run) == true
    /** Keeps the owner's Stop for a whole task, sends it now and again until Core confirms it. */
    internal fun stopTask(owner: String, task: String, attempted: (StopAttempt) -> Unit) {
        installed?.stopTask(owner, task, attempted) ?: attempted(StopAttempt.LOST)
    }
    internal fun inbox(task: String) = installed?.inbox(task).orEmpty()
    internal fun open(row: WakeView) { installed?.open(row) }
    internal fun openRun(identity: String, route: String, current: () -> Boolean) {
        installed?.openRun(identity, route, current)
    }
    internal fun searchAvailable(owner: String) = installed?.matches(owner) == true
    internal fun returnToRun(owner: String, run: SearchRun) = installed?.returnToRun(owner, run) == true

    internal fun bind(
        host: AndroidWorkflowHost, binding: WorkflowBinding, program: WorkflowProgram,
        journal: WorkflowJournal, source: ScheduleSource?,
    ) {
        val alarms = installed ?: return
        if (source == null || source.owner != binding.owner) return
        alarms.supply(source)
        alarms.visible = VisibleHost(host, binding)
        journal.changed = { alarms.changed(journal, binding, program) }
        alarms.changed(journal, binding, program)
    }

    internal fun release(host: AndroidWorkflowHost) {
        val alarms = installed ?: return
        if (alarms.visible?.host === host) {
            alarms.visible = null
            alarms.refresh()
        }
    }
}

private data class VisibleHost(val host: AndroidWorkflowHost, val binding: WorkflowBinding)

private class PhoneAlarms(
    private val app: Application, private val phone: WorkflowPhone,
) : WakePlatform, Application.ActivityLifecycleCallbacks {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lemma-workflow-reminders") }
    private val main = Handler(Looper.getMainLooper())
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val listener = AlarmManager.OnAlarmListener { refresh() }
    private var owner: String? = null
    @Volatile private var version = -1L
    @Volatile private var source: ScheduleSource? = null
    @Volatile var visible: VisibleHost? = null
    @Volatile private var foreground = false
    @Volatile private var views = emptyList<WakeView>()
    private var queue: WakeScheduler? = null
    private val stopListener: AlarmManager.OnAlarmListener = AlarmManager.OnAlarmListener { sendStops() }
    private var stops: Pair<String, WorkflowStops>? = null

    fun attach() {
        app.registerActivityLifecycleCallbacks(this)
        val events = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= 28) {
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            }
        }
        val changes = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = refresh()
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(changes, events, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(changes, events)
        // When the network returns, a waiting Stop is sent without waiting for its next delay.
        runCatching {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = sendStops()
                })
        }
        sessionChanged()
    }

    private fun update(operation: (WakeScheduler) -> Unit = {}) {
        worker.execute {
            try {
                val stamp = phone.version()
                if (stamp % 2L != 0L) return@execute
                val identity = phone.owner()?.takeIf { it.matches(opaqueId) }
                if (phone.version() != stamp) return@execute
                if (owner != identity) {
                    views = emptyList()
                    queue?.erase()
                    queue = null
                    owner = identity
                    if (source?.owner != identity) source = null
                    if (visible?.binding?.owner != identity) visible = null
                }
                version = stamp
                if (identity == null) return@execute
                val active = queue ?: WakeScheduler(
                    androidWorkflowJournal(app, identity, "native-phone", "alarm-queue-v1"), this, { source },
                ).also { queue = it }
                if (!currentOwner()) return@execute
                operation(active)
                active.reconcile()
                views = active.views()
            } catch (_: Exception) {
                // A failed read, permission or storage operation must not create a new grant.
                queue = null
                views = emptyList()
                schedule(null)
            }
        }
    }

    fun sessionChanged() {
        version = -1L
        source = null
        visible = null
        views = emptyList()
        refresh()
    }

    fun sourceFor(owner: String) = source?.takeIf { it.owner == owner && currentOwner() }

    // Reconcile only once the entire response is present so keep-one can coalesce overlapping slots.
    fun supply(next: ScheduleSource, tickets: List<WakeTicket> = emptyList()) = update { queue ->
        if (owner == next.owner && next.enabled()) {
            source = next
            tickets.forEach { queue.enqueue(it) }
        }
    }

    fun withdraw(prior: ScheduleSource) = update { if (source === prior) source = null }
    fun refresh() {
        update()
        sendStops()
    }

    fun sendStops(): Unit = worker.execute {
        alarms?.cancel(stopListener)
        val identity = owner?.takeIf { currentOwner() } ?: return@execute
        val pending = stops?.takeIf { it.first == identity }?.second
            ?: androidWorkflowStops(app, identity).also { stops = identity to it }
        val delay = runCatching {
            pending.send(SystemClock.elapsedRealtime()) {
                if (it.wholeTask) currentOwner() && phone.stopTask(identity, it.task)
                else currentOwner() && phone.stopRun(identity, it.task, it.run)
            }
        }.getOrNull() ?: return@execute
        alarms?.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delay,
            "lemma-workflow-stop", stopListener, main)
    }

    // Neither the browser's worker nor a waiting reminder may delay the first attempt.
    fun stopTask(identity: String, task: String, attempted: (StopAttempt) -> Unit) {
        CompletableFuture.runAsync {
            val result = runCatching {
                androidWorkflowStops(app, identity).begin(PendingStop(task)) { phone.stopTask(identity, it.task) }
            }.getOrDefault(StopAttempt.LOST)
            main.post { attempted(result) }
            if (result == StopAttempt.WAITING) sendStops()
        }
    }

    fun stopping(identity: String, run: String) =
        runCatching { androidWorkflowStops(app, identity).waiting(run) }.getOrDefault(true)

    fun cancel(identity: String, key: String) = update { if (owner == identity) it.cancel(key) }

    fun changed(journal: WorkflowJournal, binding: WorkflowBinding, program: WorkflowProgram) = update { active ->
        if (binding.owner != owner) return@update
        val row = journal.read()
        val key = fingerprint((binding.task + "\n" + journal.run).toByteArray())
        if (row == null) {
            active.cancel(key)
            return@update
        }
        if (row.text("binding") != binding.pin() || row.text("program") != program.digest) return@update
        val cp = Cursor(row.getJSONObject("cursor"))
        if (cp.status in terminal || row.optBoolean("stop_pending")) active.cancel(key)
        else if (!row.has("outbox")) WakeTicket.fromCheckpoint(row, binding, program)?.let { active.enqueue(it) }
    }

    fun inbox(task: String): List<WakeView> =
        if (currentOwner()) views.filter { it.task == task } else emptyList()

    fun openRun(identity: String, route: String, current: () -> Boolean) {
        if (!currentOwner() || identity != owner || !current() ||
            !io.github.mymayankyadav.lemma.browser.journey.WorkflowRoute.accepted(route)) return
        runCatching {
            val intent = phone.open(route)
            if (currentOwner() && identity == owner && current()) intent.send()
        }
    }

    fun matches(expected: String) = currentOwner() && expected == owner && expected == phone.owner()

    fun returnToRun(expected: String, run: SearchRun): Boolean {
        if (!matches(expected)) return false
        return runCatching {
            val target = phone.open(run.returnPath)
            if (!matches(expected)) return false
            target.send()
            true
        }.getOrDefault(false)
    }

    fun open(row: WakeView) {
        if (!currentOwner() || row !in views) return
        runCatching { phone.open(row.route).send() }.onSuccess {
            update { if (row in views) it.acknowledge(row.key) }
        }
    }

    override fun currentOwner(): Boolean = version >= 0 && version % 2L == 0L && version == phone.version() && owner != null

    override fun device(): DeviceState {
        val power = app.getSystemService(PowerManager::class.java)
        val lock = app.getSystemService(KeyguardManager::class.java)
        val activity = app.getSystemService(ActivityManager::class.java)
        val current = source?.takeIf { currentOwner() && it.owner == owner }
        val enabled = current?.enabled() == true
        val online = enabled && current?.online() == true
        val notifications = online && current?.alertsAllowed() == true && manager?.areNotificationsEnabled() == true &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        val now = WakeClock(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT).toLong())
        return DeviceState(now, enabled, current != null, online,
            power?.isInteractive == true && lock?.isDeviceLocked == false && !lock.isKeyguardLocked,
            power?.isDeviceIdleMode != false, Build.VERSION.SDK_INT >= 28 && activity?.isBackgroundRestricted != false,
            notifications, current?.quietUntil(), foreground)
    }

    override fun watch(ticket: WakeTicket): Boolean {
        val seat = visible ?: return false
        val live = seat.host.live()
        return currentOwner() && seat === visible &&
            tickVisible(ticket, seat.host.run, seat.binding, live, seat.host.runner, source?.personalGrantAgeMs(ticket))
    }

    override fun approvedLookup(ticket: WakeTicket) = currentOwner() && ticket.need == Need.PUBLIC_LOOKUP &&
        phone.publicRead(checkNotNull(ticket.grant), checkNotNull(ticket.recipe))

    override fun schedule(delay: Long?) {
        val scheduler = alarms ?: return
        scheduler.cancel(listener)
        if (delay == null || !currentOwner()) return
        scheduler.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay,
            "lemma-workflow", listener, main)
    }

    override fun post(notice: WakeNotice): Boolean {
        val notices = manager ?: return false
        val authority = source ?: return false
        if (!notices.areNotificationsEnabled() || !currentOwner() || !authority.alertsAllowed() ||
            (authority.quietUntil() ?: 0L) > System.currentTimeMillis()) return false
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        notices.createNotificationChannel(NotificationChannel(CHANNEL, "Workflow Inbox", NotificationManager.IMPORTANCE_DEFAULT))
        if (notices.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val notification = Notification.Builder(app, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(notice.title).setContentText(notice.text).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
            .setContentIntent(phone.open(notice.route)).build()
        if (!currentOwner() || source !== authority || !authority.alertsAllowed()) return false
        notices.notify(notice.key, NOTICE, notification)
        return true
    }

    override fun dismiss(key: String) { manager?.cancel(key, NOTICE) }
    override fun onActivityResumed(activity: Activity) { foreground = true; refresh() }
    override fun onActivityPaused(activity: Activity) { foreground = false; refresh() }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val CHANNEL = "lemma.workflow.inbox"
        const val NOTICE = 40917
    }
}
