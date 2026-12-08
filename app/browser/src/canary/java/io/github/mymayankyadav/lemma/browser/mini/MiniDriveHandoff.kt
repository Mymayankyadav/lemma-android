package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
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

/** Opens the Kit's existing, non-exported full Drive host after owner setup and verified Core authorization. */
internal class MiniDriveHandoff(
    private val activity: Activity,
    private val address: () -> String?,
    private val ownerPresent: () -> Boolean,
) : AutoCloseable {
    private val ui = Handler(Looper.getMainLooper())
    private val prepared = AtomicReference<InstalledBrowserGateway.BrowserBinding?>()
    private var prompt: AlertDialog? = null
    private var drive: AutoCloseable? = null
    private var lease: CommandGateway.Lease? = null
    private var requestInFlight = false
    private var closed = false
    private val expire = Runnable { stop() }
    private val gateway = InstalledBrowserGateway(activity, address, { binding, current ->
        val result = CompletableFuture<Unit>()
        if (binding.setup.mode() == Mode.DRIVE && current()) {
            prepared.set(binding)
            result.complete(Unit)
        } else result.completeExceptionally(IllegalStateException("The Drive request changed"))
        result
    }, ::stop, ::stop)

    fun open(taskId: String) {
        if (closed || taskId.isBlank() || prompt != null || requestInFlight || drive != null ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !ownerPresent()) return
        val startAddress = SessionPage.selected(address()) ?: return
        val task = EditText(activity).apply {
            setHint(R.string.mini_drive_task)
            filters = arrayOf(InputFilter.LengthFilter(200))
        }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.mini_drive_open).setView(task)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mini_drive_continue, null).create()
        prompt = dialog
        dialog.setOnDismissListener { if (prompt === dialog) prompt = null }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val description = task.text.toString().trim()
            if (description.isEmpty()) task.setError(activity.getString(R.string.mini_drive_task))
            else {
                dialog.dismiss()
                start(startAddress.toASCIIString(), description)
            }
        }
    }

    private fun start(startAddress: String, task: String) {
        requestInFlight = true
        gateway.start(Setup(Mode.DRIVE, null, null, task, "research", false)).whenComplete { started, failure ->
            ui.post {
                requestInFlight = false
                val binding = prepared.get()
                val origin = binding?.address?.let(SessionPage::origin)
                if (closed || failure != null || started == null || binding == null || origin == null ||
                    !ownerPresent() || startAddress != SessionPage.selected(address())?.toASCIIString() ||
                    startAddress != binding.address?.toASCIIString() || !binding.window.approval().current() ||
                    !binding.policy.permitsRead(origin)) {
                    stop()
                    if (!closed) unavailable()
                    return@post
                }
                try {
                    val rules = binding.policy.inputs(origin, ActionClass.READ)
                    val policy = DrivePolicy(binding.policy.engine, rules.request,
                        siteRule = { binding.policy.inputs(origin, it).site },
                        sessionRule = { binding.policy.inputs(origin, it).session },
                        relaxation = { binding.policy.inputs(origin, it).relaxation })
                    lease = gateway.connect(started.permit(), object : CommandGateway.Recipient {
                        // The dedicated browser activity owns Drive. No command runs on the Personal tab.
                        override fun run(work: CommandGateway.Work) = CompletableFuture.completedFuture(CommandGateway.Outcome.refused("unsupported"))
                        override fun stopped() {
                            ui.post { if (prepared.get() === binding) stop() }
                        }
                    })
                    ui.postDelayed(expire, Duration.between(Instant.now(), binding.permit.ends()).toMillis().coerceAtLeast(0))
                    drive = GuardedDriveEntry.open(activity, startAddress, policy,
                        AuditDestination("lemma-guarded-drive", binding.policy.networkAudit)) {
                        if (prepared.get() === binding) stop()
                    }
                } catch (_: RuntimeException) {
                    stop()
                    unavailable()
                }
            }
        }
    }

    private fun stop() {
        ui.removeCallbacks(expire)
        val active = drive
        drive = null
        val commandLease = lease
        lease = null
        val binding = prepared.getAndSet(null)
        active?.close()
        commandLease?.close()
        if (binding != null) gateway.pause(binding.permit.session(), Pause.EXPIRED)
    }

    private fun unavailable() = Toast.makeText(activity, R.string.mini_drive_unavailable, Toast.LENGTH_SHORT).show()

    override fun close() {
        closed = true
        prompt?.dismiss()
        stop()
        gateway.close()
    }
}
