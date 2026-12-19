package io.github.mymayankyadav.lemma.browser.features

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.drive.*
import io.github.mymayankyadav.lemma.browser.securefill.DriveOwnerApproval
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane
import io.github.mymayankyadav.lemma.browser.session.GeckoKitSeat
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.*

/** One authenticated activity. No task, authority, private event or URI is saved across processes. */
internal class DriveTaskController private constructor(
    private val activity: BrowserActivity,
    private val pane: BrowserSessionPane,
    private val page: FrameLayout,
    private val seat: () -> GeckoKitSeat?,
    private val remount: () -> Unit,
    private val channel: DriveDeviceChannel,
) : AutoCloseable {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lemma-drive-task") }
    private val main = Executor { handler.post(it) }
    @Volatile private var closed = false
    @Volatile private var present = false
    private var reported = false
    private var reporting = false
    private var lastPoll = 0L
    private var chosen: Pair<Setup, DriveTaskRef>? = null
    private var notified: Set<Pair<DecisionRef, Int>> = emptySet()
    private val approval = DriveOwnerApproval(activity, channel.gateway, { channel.connection }, worker, main, ::summary)
    private val staging = DriveStaging(activity.contentResolver, channel) { channel.enabled() && host.live(it) }
    private lateinit var host: AndroidDriveTaskHost
    private val decisions = DriveDecisions(worker, main, { present && !closed && channel.enabled() },
        { domain, ref -> host.presented(domain, ref) }, { host.recheck(it) }, approval::sign,
        { exact, current ->
            val reply = channel.post(exact) { current() && channel.enabled() && onOwnerThread { true } }
            val value = reply.optJSONObject("value")
            when (JSONObject(exact.getString("statement_json")).getString("action")) {
                "approve" -> value?.opt("outcome") == "approved"
                "deny" -> value?.opt("outcome") == "denied"
                "release" -> value?.optJSONObject("case")?.opt("state") == "released"
                "confirm" -> value?.opt("accepted") == true || value?.opt("state") == "confirmed"
                "revoke", "decline", "replace", "handle_myself" ->
                    value?.opt("accepted") == true || value?.opt("state") == "ended"
                else -> value?.opt("accepted") == true
            }
        }, { host.refresh() })
    private var panel: LinearLayout? = null
    private var visibilityKey: List<DriveLiveTab> = emptyList()
    private var thread: NativeDriveThread? = null
    private var displayed: DriveTaskRef? = null
    private val presses = DecisionPresses()
    private val header = button("") { if (host.needsMain()) settings() else openThread() }.apply {
        isSaveEnabled = false
        visibility = View.GONE
    }

    init {
        host = AndroidDriveTaskHost(channel, worker, main, staging::upload, decisions, ::openCard, ::changed)
        host.eligible = channel::enabled
        host.showThread = ::openThread
        host.nativeCurrent = { session, tab ->
            onOwnerThread {
                seat()?.currentTaskTab(session, tab.ref, tab.profile.wire, tab.version, tab.site) == true
            }
        }
        (page.parent as LinearLayout).addView(header, 1)
        pane.taskHost(::choice) { approval.promptShowing && !closed }
    }

    private fun onOwnerThread(test: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return !closed && pane.visibleAndUnlocked() && test()
        val check = FutureTask { !closed && pane.visibleAndUnlocked() && test() }
        if (!handler.post(check)) return false
        return runCatching { check.get(1, TimeUnit.SECONDS) }.getOrDefault(false)
    }

    fun resume() {
        if (closed) return
        handler.removeCallbacks(poll)
        handler.post(poll)
        if (reporting) return
        reporting = true
        worker.execute {
            val enabled = runCatching { channel.start() }.getOrDefault(false)
            main.execute {
                reporting = false
                if (!closed && enabled != reported) {
                    reported = enabled
                    if (!enabled) {
                        dismiss()
                        approval.cancel()
                        if (seat()?.driveTask != null) pane.stopSession()
                    }
                    remount()
                }
            }
        }
    }

    fun pause() {
        handler.removeCallbacks(poll)
        present = false
        approval.cancel()
    }

    private val poll = object : Runnable {
        override fun run() {
            if (closed) return
            present = pane.foregroundForPicker() && (activity.hasWindowFocus() || approval.promptShowing)
            if (reported && !reporting && !channel.enabled()) {
                reported = false
                approval.cancel()
                changed(null)
                if (seat()?.driveTask != null) pane.stopSession()
                remount()
            }
            if (reported && present && !reporting && channel.enabled() && activity.hasWindowFocus()) {
                seat()?.observeTaskTab()
                if (SystemClock.elapsedRealtime() - lastPoll >= 3_000L) {
                    lastPoll = SystemClock.elapsedRealtime()
                    host.refresh()
                }
            }
            handler.postDelayed(this, 250L)
        }
    }

    private fun enabled() = reported && !closed && channel.enabled()
    private fun available() = enabled() && pane.visibleAndUnlocked()
    private fun snapshot() = if (enabled()) host.snapshot() else null

    internal val controls = io.github.mymayankyadav.lemma.browser.journey.InstalledWorkflowKit()
    fun companion() = if (!enabled()) null else companionBinding

    // Companion, the native thread and the active seat must observe the same link.
    private val companionBinding by lazy(LazyThreadSafetyMode.NONE) {
        DriveTaskCompanionHost(host, ::snapshot, { task ->
            if (host.live(task)) {
                val stopSeat = seat()?.driveTask?.task == task.value
                host.stop(task)
                if (stopSeat) pane.stopSession()
            }
        }, { done ->
            activity.pickTaskFile { uri ->
                if (uri == null || !enabled()) done(null)
                else worker.execute {
                    val file = runCatching { staging.describe(uri) }.getOrNull()
                    main.execute { done(file?.takeIf { enabled() }) }
                }
            }
        }, ::settings, enabled = true).also(controls::prepare)
    }

    private fun choice(): BrowserSessionPane.TaskChoice? {
        val current = snapshot()?.takeIf { it.sessionRef == null } ?: return null
        return object : BrowserSessionPane.TaskChoice {
            override fun title() = current.title
            override fun select(selection: Setup): Boolean {
                if (!available() || current.task != snapshot()?.task) return false
                chosen = selection to current.task
                return true
            }
        }
    }

    fun binding(selection: Setup, session: UUID): DriveTaskBinding? {
        val option = chosen ?: return null
        chosen = null
        if (option.first !== selection) return null
        check(available() && snapshot()?.task == option.second)
        return checkNotNull(host.session(session))
    }

    private fun summary(card: OwnerOperationCard): String? {
        val current = snapshot()?.takeIf { it.task.value == card.task } ?: return null
        val scope = card.scope?.let(::JSONObject)
        if (card.domain == "drive-participant-v1") {
            val participant = current.participants.singleOrNull { it.ref.value == card.ref } ?: return null
            if (scope == null) return participant.role.label + " · " + participant.name
            if (scope.getString("resource") == "site")
                return participant.name + " · Read " + scope.getString("site")
            val file = current.files.singleOrNull {
                it.ref == scope.getString("resource_ref") && it.version == scope.getInt("file_version")
            } ?: return null
            return participant.name + " · " + file.access.label + " · " + file.name + " v" + file.version
        }
        val decision = current.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
            it.request.ref.value == card.ref && it.request.digest == card.digest
        }?.request
        if (decision != null) return listOfNotNull(decision.site, decision.field,
            decision.file?.let { it + " v" + decision.fileVersion }).joinToString(" · ")
        return if (card.domain == APPOINTMENT) "Security appointment · " + current.title
            else "Security case · " + current.title
    }

    private fun changed(state: DriveTaskSnapshot?) {
        if (closed) return
        val current = snapshot()
        header.visibility = if (current == null) View.GONE else View.VISIBLE
        header.text = if (current == null) "" else current.title + if (host.needsMain()) " · Add Main" else " · Open task"
        if (current == null || state == null || current.task != displayed) dismiss() else {
            thread?.render(current)
            if (panel != null && thread == null && visibilityKey != current.liveTabs) dismiss()
        }
        val requests = current?.events?.filterIsInstance<DriveTaskEvent.Decision>().orEmpty().map { it.request }
        presses.retain(requests)
        val privateRequests = requests.filter { it.transient && it.state == DecisionState.WAITING }
            .map { it.ref to it.revision }.toSet()
        if (privateRequests.any { it !in notified } && available()) CompanionRelay.notifyPrivate(activity)
        notified = privateRequests
    }

    fun deliverInbox() {
        if (!pane.visibleAndUnlocked()) return
        val link = DriveInboxActivity.take() ?: return
        val request = link.resolve(snapshot(), Instant.now())
        if (request == null) unavailable() else openCard(request.ref)
    }

    private fun unavailable() {
        Toast.makeText(activity, "This request is no longer open.", Toast.LENGTH_SHORT).show()
    }

    private fun openCard(ref: DecisionRef) {
        val view = snapshot() ?: return unavailable()
        val request = view.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
            it.request.ref == ref && host.presented("drive-decision-v1", ref.value)?.digest == it.request.digest
        }?.request ?: return unavailable()
        val area = surface(view) ?: return
        area.addView(ScrollView(activity).apply {
            addView(DecisionCard.view(activity, request, host, ::snapshot, presses = presses))
        })
    }

    private fun openThread() {
        val view = snapshot() ?: return
        val binding = companion() ?: return
        val area = surface(view) ?: return
        area.addView(button("Access and invitations", ::settings))
        if (WorkflowAlarms.inbox(view.task.value).isNotEmpty()) {
            area.addView(button("Workflow Inbox", ::workflowInbox))
        }
        val group = NativeDriveThread(activity, binding, ::available)
        thread = group
        area.addView(group, LinearLayout.LayoutParams(-1, 0, 1f))
        group.render(view)
    }

    private fun workflowInbox() {
        val view = snapshot() ?: return unavailable()
        val area = surface(view) ?: return
        val rows = WorkflowAlarms.inbox(view.task.value)
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        if (rows.isEmpty()) list.addView(TextView(activity).apply { text = "Nothing is waiting." })
        rows.forEach { row ->
            val detail = buildString {
                append(row.reason.label)
                row.earliest?.let { append("\nEarliest possible wake · ").append(format.format(java.util.Date(it))) }
                append("\nWindow ends · ").append(format.format(java.util.Date(row.cutoff)))
                append("\nOpen in Lemma")
            }
            list.addView(button(detail) {
                if (snapshot()?.task == view.task) WorkflowAlarms.open(row)
            })
        }
        area.addView(ScrollView(activity).apply { addView(list) })
    }

    private fun settings() {
        val view = snapshot() ?: run {
            Toast.makeText(activity, "Add a file to choose upload-only or Main read access. Each grant requires your screen lock.",
                Toast.LENGTH_LONG).show()
            return
        }
        val area = surface(view) ?: return
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        area.addView(ScrollView(activity).apply { addView(actions) })
        actions.addView(TextView(activity).apply {
            text = "Access applies only during this Drive. Each grant requires your screen lock."
        })
        view.participants.filter { it.role == ParticipantRole.MAIN && it.live(Instant.now()) }.forEach { participant ->
            view.liveTabs.lastOrNull()?.let { tab ->
                actions.addView(button("Allow " + participant.name + " to read " + tab.site) {
                    host.grantSite(participant.ref, tab, ::result)
                })
            }
            view.files.filter { it.expiresAt > Instant.now() }.forEach { file ->
                actions.addView(button(participant.name + " · " + file.access.label + " · " + file.name + " v" + file.version) {
                    host.grantFile(participant.ref, file, ::result)
                })
            }
        }
        fun invite(request: AndroidDriveTaskHost.WorkerRequest?) {
            host.requestInvitation(request) { invitation ->
                if (invitation == null || !available() || displayed != view.task) return@requestInvitation unavailable()
                actions.addView(WorkerCards.invitation(activity, invitation, Instant::now) {
                    available() && displayed == view.task && (request != null || host.needsMain())
                })
            }
        }
        if (host.needsMain()) actions.addView(button("Invite Main") { invite(null) })
        host.workers().forEach { worker ->
            actions.addView(button("Invite " + worker.role + " · " + worker.output) { invite(worker) })
        }
    }

    private fun result(outcome: DecisionOutcome) {
        Toast.makeText(activity, if (outcome == DecisionOutcome.ACCEPTED) "Access granted." else "Access not granted.",
            Toast.LENGTH_SHORT).show()
    }

    private fun button(label: String, action: () -> Unit) = Button(activity).apply {
        text = label
        isAllCaps = false
        filterTouchesWhenObscured = true
        setOnClickListener { if (available()) action() }
    }

    private fun surface(view: DriveTaskSnapshot): LinearLayout? {
        if (!available()) return null
        dismiss()
        displayed = view.task
        visibilityKey = view.liveTabs
        val area = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isSaveFromParentEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            setBackgroundColor(if (night) 0xff262624.toInt() else 0xfffaf9f5.toInt())
            val inset = (12 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
            addView(button("Back to browser") { dismiss() })
        }
        page.addView(area, FrameLayout.LayoutParams(-1, -1))
        panel = area
        return area
    }

    fun dismiss(): Boolean {
        val area = panel ?: return false
        approval.cancel()
        thread?.clear()
        thread = null
        page.removeView(area)
        panel = null
        displayed = null
        visibilityKey = emptyList()
        return true
    }

    override fun close() {
        closed = true
        pause()
        dismiss()
        controls.close()
        decisions.close()
        host.close()
        worker.execute { channel.close() }
        worker.shutdown()
    }

    companion object {
        fun create(activity: BrowserActivity, pane: BrowserSessionPane, page: FrameLayout,
                   seat: () -> GeckoKitSeat?, remount: () -> Unit): DriveTaskController? {
            if (Build.VERSION.SDK_INT < 30) return null
            val gateway = AndroidLifeGateway.instance() ?: return null
            val core = CompanionCore.access ?: return null
            if (core.current() == null) return null
            return runCatching {
                DriveTaskController(activity, pane, page, seat, remount, DriveDeviceChannel(activity, gateway, core))
            }.getOrNull()
        }
    }
}
