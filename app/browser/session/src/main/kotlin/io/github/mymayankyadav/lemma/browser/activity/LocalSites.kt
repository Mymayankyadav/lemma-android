package io.github.mymayankyadav.lemma.browser.activity

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.KeyguardManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mymayankyadav.lemma.browser.activity.ledger.*
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.function.LongSupplier
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.lemma.browser.shell.ManualTabView

internal interface SiteKit {
    fun enabled(): Boolean
    fun registerHistory(erase: () -> Boolean): AutoCloseable
    fun attach(
        view: ManualTabView, revision: Long, choices: List<Selection>, current: () -> Boolean,
        emit: (LocalSignal) -> Unit,
    ): AutoCloseable?
}

/** Process-local Android owner. Only the selected Kit implementation can provide browser signals. */
object LocalSites {
    @Volatile internal var installed: SiteDevice? = null
        private set

    /** The app's main process alone holds the totals. Every other process of the app stays without an owner. */
    @JvmStatic @Synchronized fun install(app: Application, version: LongSupplier) {
        if (installed == null && mainProcess(app)) installed = SiteDevice(app, version)
    }

    private fun mainProcess(app: Application): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Application.getProcessName()
        else app.getSystemService(ActivityManager::class.java)?.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }?.processName
        return name != null && name == app.applicationInfo.processName
    }

    @JvmStatic fun ownerChanged(owner: String?, session: String?, until: Long, version: Long) {
        installed?.ownerChanged(owner, session, until, version)
    }

    @JvmStatic fun settingsAvailable(): Boolean = installed?.canManage() == true

    @JvmStatic fun settings(activity: Activity, owner: String?) {
        val device = installed ?: return
        if (owner != null && device.active()?.owner == owner && device.unlocked()) siteSettings(activity, device)
    }

    @JvmStatic fun dismiss(activity: Activity) { installed?.dismiss(activity) }

    internal fun track(view: ManualTabView, state: () -> WindowState): SiteWindow? =
        installed?.takeIf { it.kit != null }?.let { SiteWindow(it, view, state).apply { run() } }
}

internal class SiteDevice(private val app: Application, private val version: LongSupplier) {
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "lemma-site-totals") }
    private val main = Handler(Looper.getMainLooper())
    private val fence = AtomicLong()
    private val reads = AtomicLong()
    fun generation() = fence.get()
    fun readGeneration() = reads.get()
    fun invalidateReads() { reads.incrementAndGet() }
    private val lock = app.getSystemService(KeyguardManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val vault = SiteVault(app.noBackupFilesDir.toPath(), ::key)
    private val ledger = SiteLedger(vault, ::clock, ::enabled) { kit != null }
    @Volatile private var owner: SiteOwner? = null
    @Volatile private var stamp = -1L
    @Volatile private var expiry = 0L
    @Volatile var kit: SiteKit? = null
        private set
    @Volatile var revision = -1L
        private set
    private var registration: AutoCloseable? = null
    private var dialog: android.app.Dialog? = null

    private fun clock() = SiteClock(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT).toLong())

    private fun key(): SecretKey {
        val alias = "lemma.local.site.totals.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null)
        if (existing != null) return existing as SecretKey
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(alias, purposes).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    /** Register before activating collection, including when the flag is off and paused rows remain. */
    @Synchronized fun installKit(next: SiteKit) {
        check(registration == null)
        registration = next.registerHistory(::eraseHistory)
        kit = next
    }

    fun unlocked() = power?.isInteractive == true && lock?.isDeviceLocked == false && !lock.isKeyguardLocked

    fun active(): SiteOwner? = owner?.takeIf {
        stamp >= 0 && stamp % 2L == 0L && stamp == version.asLong && System.currentTimeMillis() < expiry
    }

    // An owner can always erase existing records, even after an app downgrade or a flag change.
    fun canManage() = enabled() || vault.hasLocalData()

    fun enabled() = active() != null && runCatching { kit?.enabled() == true }.getOrDefault(false)

    fun show(next: android.app.Dialog, dismissed: () -> Unit = {}) {
        dialog?.dismiss()
        dialog = next
        next.setOnDismissListener { if (dialog === next) dialog = null; dismissed() }
        next.show()
    }

    fun dismiss(activity: Activity? = null) {
        if (activity == null || dialog?.ownerActivity === activity) dialog?.dismiss()
    }

    fun ownerChanged(identity: String?, session: String?, until: Long, snapshot: Long) {
        invalidateReads()
        val generation = fence.incrementAndGet()
        stamp = -1L
        owner = null
        main.post { dismiss() }
        writer.execute {
            try {
                // Process every withdrawal even if a new sign-in arrives before this worker runs.
                val next = identity?.let { SiteOwner(it, session ?: "inactive") }
                ledger.session(next)
                if (generation == fence.get() && snapshot == version.asLong && session != null) {
                    revision = ledger.revision
                    expiry = until
                    owner = next
                    stamp = snapshot
                }
            } catch (_: Exception) { invalidate() }
        }
    }

    private fun invalidate() {
        invalidateReads()
        stamp = -1L
        owner = null
        revision = -1L
        fence.incrementAndGet()
        main.post { dismiss() }
    }

    /** A deletion never reports success before durable erasure. Old queued reads cannot publish afterward. */
    private fun eraseHistory(): Boolean {
        invalidateReads()
        fence.incrementAndGet()
        revision = -1L
        main.post { dismiss() }
        return try {
            writer.submit<Boolean> {
                try {
                    ledger.erase()
                    revision = ledger.revision
                    true
                } catch (_: Exception) {
                    invalidate()
                    false
                }
            }.get(10, TimeUnit.SECONDS)
        } catch (_: Exception) { false }
    }

    fun <T> submit(user: SiteOwner, task: (SiteLedger) -> T): CompletableFuture<T> {
        val request = fence.get()
        val reply = CompletableFuture<T>()
        fun valid() = request == fence.get() && active() == user && ledger.identity() == user
        writer.execute {
            if (!valid()) { reply.cancel(false); return@execute }
            try {
                val output = task(ledger)
                if (revision != ledger.revision) invalidateReads()
                revision = ledger.revision
                if (valid()) reply.complete(output) else reply.cancel(false)
            } catch (_: Exception) {
                invalidate()
                reply.cancel(false)
            }
        }
        return reply
    }
}

internal class SiteWindow(
    private val device: SiteDevice, private val view: ManualTabView, private val state: () -> WindowState,
) : Runnable, AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var binding: AutoCloseable? = null
    private var ticket: WindowGrant? = null
    private var user: SiteOwner? = null
    private var closed = false
    private var opening = false
    private var mount = 0L
    private var attending = false
    private var authority = -1L

    fun refresh() {
        main.removeCallbacks(this)
        run()
    }

    override fun run() {
        if (closed) return
        val current = device.active()
        val live = state()
        val grant = ticket
        val enabled = device.enabled()
        if (grant != null && (device.generation() != authority || device.revision != grant.revision ||
            user != current || !enabled || !live.personal)) {
            if (current != null && current == user && !enabled) device.submit(current) { it.unavailable() }
            release()
        }
        if (current != null && enabled) {
            val ready = ticket
            if (!device.unlocked() || !live.eligible()) {
                if (ready != null && attending) {
                    attending = false
                    device.submit(current) { it.blur(ready) }
                }
            } else if (ready != null) {
                val resumeAt = SystemClock.elapsedRealtime()
                if (attending) device.submit(current) { it.heartbeat(ready, live) }
                else {
                    attending = true
                    device.submit(current) { it.resume(ready, live, resumeAt) }
                }
            } else if (!opening) attach(current, live)
        }
        main.postDelayed(this, 5000L)
    }

    private fun attach(identity: SiteOwner, live: WindowState) {
        val id = ++mount
        authority = device.generation()
        opening = true
        device.submit(identity) { ledger ->
            ledger.open(live)?.let { it to ledger.choices() }
        }.whenComplete { result, _ ->
            main.post {
                opening = false
                if (result == null) return@post
                val (grant, choices) = result
                fun current() = !closed && mount == id && device.active() == identity &&
                    authority == device.generation() && device.revision == grant.revision && device.enabled()
                if (current() && state().eligible() && device.unlocked()) {
                    attending = true
                    ticket = grant
                    user = identity
                    binding = device.kit?.attach(view, grant.revision, choices, ::current) { signal ->
                        val visible = state()
                        if (current() && attending && visible.eligible() && device.unlocked()) {
                            device.submit(identity) { it.observe(grant, visible, signal) }
                        }
                    }
                    if (binding == null) release()
                } else device.submit(identity) { it.close(grant) }
            }
        }
    }

    private fun release() {
        mount++
        attending = false
        binding?.close()
        binding = null
        val grant = ticket
        if (grant != null) user?.let { identity -> device.submit(identity) { it.close(grant) } }
        user = null
        ticket = null
    }

    override fun close() {
        closed = true
        main.removeCallbacks(this)
        release()
    }
}
