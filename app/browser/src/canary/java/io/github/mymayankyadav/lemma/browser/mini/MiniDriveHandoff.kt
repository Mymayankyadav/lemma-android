package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.R
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Pause
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway
import io.github.mymayankyadav.lemma.browser.session.SessionPage
import io.github.mymayankyadav.lemma.gateway.CommandGateway
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import org.lemma.browser.guard.AuditDestination
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.GuardedDriveEntry
import org.lemma.browser.rules.ActionClass
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/** Opens the existing full Drive host after a native owner tap and verified Core authorization. */
internal class MiniDriveHandoff(
    private val activity: Activity,
    private val address: () -> String?,
    private val ownerPresent: () -> Boolean,
    private val selectedTab: () -> String?,
    private val endWatch: () -> Unit,
) : AutoCloseable {
    /** The authorization boundary is separate from UI focus and the actual guarded Activity launch. */
    internal data class Approved(
        val address: String,
        val expires: Instant,
        val policy: DrivePolicy,
        val audit: AuditDestination,
        val current: () -> Boolean,
        val connect: () -> AutoCloseable,
        val revoke: () -> Unit,
    )

    internal fun interface Authorizer {
        fun request(task: String): CompletableFuture<Approved>
    }

    private val ui = Handler(Looper.getMainLooper())
    private val prepared = AtomicReference<InstalledBrowserGateway.BrowserBinding?>()
    private val ownerAction = MiniOwnerActionGate()
    private var pendingAction: (() -> Unit)? = null
    private var prompt: AlertDialog? = null
    private var drive: AutoCloseable? = null
    private var lease: AutoCloseable? = null
    private var approved: Approved? = null
    private var requestInFlight = false
    private var generation = 0L
    private var closed = false
    private val expire = Runnable { stop() }
    private val checkOwnerAction = Runnable { checkOwnerAction() }
    private val gateway = InstalledBrowserGateway(activity, address, { binding, current ->
        val result = CompletableFuture<Unit>()
        if (binding.setup.mode() == Mode.DRIVE && current()) {
            prepared.set(binding)
            result.complete(Unit)
        } else result.completeExceptionally(IllegalStateException("The Drive request changed"))
        result
    }, ::stop, ::stop)
    private val authorizer = Authorizer(::authorizeFromCore)

    fun takingOver(): Boolean = requestInFlight || approved != null

    fun open(taskId: String) {
        if (closed || taskId.isBlank() || taskId != selectedTab() || prompt != null || requestInFlight || drive != null ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val startAddress = SessionPage.selected(address())?.toASCIIString() ?: return
        if (MiniDriveAddress.forGuardedEntry(startAddress) == null) return
        val target = target() ?: return
        // PopupWindow dismisses synchronously; Activity focus and B39's pre-draw state return later.
        afterOwnerFocus(target) { showPrompt(target, startAddress) }
    }

    private fun showPrompt(target: String, startAddress: String) {
        val task = EditText(activity).apply {
            setHint(R.string.mini_drive_task)
            filters = arrayOf(InputFilter.LengthFilter(200))
        }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.mini_drive_open).setView(task)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mini_drive_continue, null).create()
        prompt = dialog
        dialog.setOnDismissListener { if (prompt === dialog) prompt = null }
        if (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val description = task.text.toString().trim()
            if (description.isEmpty()) task.setError(activity.getString(R.string.mini_drive_task))
            else {
                dialog.dismiss()
                // The confirmation dialog has the same focus-return boundary as the kit menu.
                afterOwnerFocus(target) { start(target, startAddress, description) }
            }
        }
    }

    private fun target(): String? {
        val id = selectedTab() ?: return null
        val page = SessionPage.selected(address())?.toASCIIString() ?: return null
        return "$id\n$page"
    }

    private fun afterOwnerFocus(target: String, action: () -> Unit) {
        ui.removeCallbacks(checkOwnerAction)
        ownerAction.arm(target, SystemClock.elapsedRealtime())
        pendingAction = action
        ui.post(checkOwnerAction)
    }

    private fun checkOwnerAction() {
        if (closed || activity.isFinishing || activity.isDestroyed) {
            cancelPending()
            return
        }
        when (ownerAction.poll(target(), ownerPresent(), SystemClock.elapsedRealtime())) {
            MiniOwnerActionGate.Decision.WAIT -> ui.postDelayed(checkOwnerAction, 16)
            MiniOwnerActionGate.Decision.RUN -> pendingAction.also { pendingAction = null }?.invoke()
            else -> pendingAction = null
        }
    }

    /** A real leave/lock/mode change cancels deferred taps; the full Drive Activity retains its own lease. */
    fun cancelPending() {
        ui.removeCallbacks(checkOwnerAction)
        ownerAction.cancel()
        pendingAction = null
        prompt?.dismiss()
        if (drive == null && requestInFlight) {
            generation++
            requestInFlight = false
            gateway.cancelPending()
            stop()
        }
    }

    private fun start(expectedTarget: String, startAddress: String, task: String) {
        requestInFlight = true
        val request = ++generation
        val authorization = try {
            // A background pause keeps Watch's Site Access window for Resume. Drive
            // needs that account slot, so end the Watch binding before authorizing.
            endWatch()
            check(ownerPresent() && expectedTarget == target())
            authorizer.request(task)
        } catch (_: RuntimeException) {
            requestInFlight = false
            unavailable()
            return
        }
        authorization.whenComplete { grant, failure ->
            ui.post {
                if (request != generation) {
                    grant?.revoke?.invoke()
                    return@post
                }
                requestInFlight = false
                if (closed || failure != null || grant == null || !ownerPresent() || expectedTarget != target() ||
                    startAddress != grant.address || !Instant.now().isBefore(grant.expires) || !grant.current()) {
                    grant?.revoke?.invoke()
                    stop()
                    if (!closed) unavailable()
                    return@post
                }
                try {
                    approved = grant
                    lease = grant.connect()
                    check(grant.current() && ownerPresent() && expectedTarget == target())
                    ui.postDelayed(expire, Duration.between(Instant.now(), grant.expires).toMillis().coerceAtLeast(0))
                    // Keep authorization and stale-page checks bound to the exact selected page,
                    // but pass the fragment-free canonical network URL required by the guard.
                    val networkAddress = checkNotNull(MiniDriveAddress.forGuardedEntry(startAddress))
                    drive = GuardedDriveEntry.open(activity, networkAddress, grant.policy, grant.audit) {
                        if (approved === grant) stop()
                    }
                } catch (_: RuntimeException) {
                    stop()
                    unavailable()
                }
            }
        }
    }

    private fun authorizeFromCore(task: String): CompletableFuture<Approved> =
        gateway.start(Setup(Mode.DRIVE, null, null, task, "research", false)).thenApply { started ->
            val binding = checkNotNull(prepared.get())
            val origin = checkNotNull(binding.address?.let(SessionPage::origin))
            check(started != null && started.permit() == binding.permit && binding.window.approval().current() &&
                binding.policy.permitsRead(origin))
            val rules = binding.policy.inputs(origin, ActionClass.READ)
            val policy = DrivePolicy(binding.policy.engine, rules.request,
                siteRule = { binding.policy.inputs(origin, it).site },
                sessionRule = { binding.policy.inputs(origin, it).session },
                relaxation = { binding.policy.inputs(origin, it).relaxation })
            Approved(checkNotNull(binding.address).toASCIIString(), binding.permit.ends(), policy,
                AuditDestination("lemma-guarded-drive", binding.policy.networkAudit),
                { prepared.get() === binding && binding.window.approval().current() && binding.policy.permitsRead(origin) },
                { gateway.connect(started.permit(), object : CommandGateway.Recipient {
                    // The dedicated Activity owns Drive. Nothing executes against the Personal tab.
                    override fun run(work: CommandGateway.Work) = CompletableFuture.completedFuture(CommandGateway.Outcome.refused("unsupported"))
                    override fun stopped() { ui.post { if (prepared.get() === binding) stop() } }
                }) },
                {
                    if (prepared.compareAndSet(binding, null)) gateway.pause(binding.permit.session(), Pause.EXPIRED)
                })
        }

    private fun stop() {
        ui.removeCallbacks(expire)
        val active = drive
        drive = null
        val commandLease = lease
        lease = null
        val grant = approved
        approved = null
        active?.close()
        commandLease?.close()
        grant?.revoke?.invoke()
        val binding = prepared.getAndSet(null)
        if (binding != null) gateway.pause(binding.permit.session(), Pause.EXPIRED)
    }

    private fun unavailable() = Toast.makeText(activity, R.string.mini_drive_unavailable, Toast.LENGTH_SHORT).show()

    override fun close() {
        closed = true
        cancelPending()
        stop()
        gateway.close()
    }
}
