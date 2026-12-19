package io.github.mymayankyadav.lemma.browser.journey

import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.drive.AndroidWorkflowHost
import io.github.mymayankyadav.lemma.browser.drive.WorkflowAlarms
import io.github.mymayankyadav.lemma.browser.drive.WorkflowRuntime
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowBinding
import io.github.mymayankyadav.lemma.browser.drive.NativeWorkflowSession
import org.lemma.browser.agent.tabs.DriveObservations
import org.lemma.browser.approvals.GeckoDriveSeat
import org.lemma.browser.shell.companion.drive.DriveTaskCompanionHost
import org.lemma.browser.shell.companion.drive.DriveTaskRef
import org.lemma.browser.shell.companion.drive.WorkflowPhase

/** One shared Companion link and one observation controller per physical Drive seat. */
internal class InstalledWorkflowKit : AutoCloseable {
    private val controls = WorkflowControls(SystemClock::elapsedRealtime)
    private var current: AutoCloseable? = null
    private var seat: GeckoDriveSeat? = null
    private var waits: DriveObservations? = null

    fun prepare(host: DriveTaskCompanionHost) {
        // With no approved native resource binding, the Kit treats file-dependent steps as unavailable.
        host.bindWorkflows(controls)
    }

    fun mount(host: DriveTaskCompanionHost, seat: GeckoDriveSeat, runtime: WorkflowRuntime,
              owner: AndroidWorkflowHost, target: WorkflowBinding): AutoCloseable? {
        val session = runtime as? NativeWorkflowSession ?: return null
        if (session.device.binding != target || session.device.run != owner.run) return null
        val admission = ActiveJourney.workflows(target.owner) ?: return null
        val authority = NativeWorkflowAdapter(session, { ActiveJourney.workflows(target.owner) === admission },
            SystemClock::elapsedRealtime, System::currentTimeMillis,
            { route -> WorkflowAlarms.openRun(target.owner, route) { ActiveJourney.workflows(target.owner) === admission } },
            owner::stop)
        fun lease(): ControlLease? {
            val live = owner.live() ?: return null
            if (!authority.approvedKit() || !live.workflows || !live.runtime || !live.ownerPresent ||
                !live.activeDevice || !live.visibleWatch || live.selectedCount != 1 || live.binding != target ||
                System.currentTimeMillis() >= target.expiresAt) return null
            val currentRun = authority.editorRun() ?: return null
            if (live.ownerPaused != (currentRun.phase == WorkflowPhase.PAUSED)) return null
            return authority.lease()?.takeIf {
                it.owner.taskId == target.task && it.owner.sessionRef == target.session &&
                    it.owner.generation == target.generation && it.run == owner.run &&
                    it.epoch == live.epoch && it.version == live.serviceVersion &&
                    it.tab.tabRef == target.tab && it.tab.profile.wireName == target.profile &&
                    it.tab.tabVersion == target.tabVersion && it.expiresAtElapsed > SystemClock.elapsedRealtime()
            }
        }
        val initial = lease() ?: return null
        if (current != null) return null
        fun exactLease() = lease()?.takeIf { it.owner == initial.owner && it.epoch == initial.epoch }
        val link = controls.attach(authority, authority, ::exactLease, { route, _ ->
            // Opening MainActivity retires the visible Android seat. Never restore an obsolete tab on return.
            WorkflowAlarms.openRun(target.owner, route) { exactLease() != null }
        }, owner::stop)
        var subscription: AutoCloseable? = null
        try {
            check(controls.runtimeAvailable())
            if (this.seat !== seat) {
                waits?.close()
                waits = seat.bindWorkflowObservations(controls.observationHost(target.task))
                this.seat = seat
            }
            val attached = authority.attachWaits(checkNotNull(waits))
            subscription = attached
            check(controls.runtimeAvailable())
            val bar = host.mountWorkflowBar(seat.view, DriveTaskRef(target.task), target.session)
            val attachment = AutoCloseable {
                try { link.close() } finally {
                    try { attached.close() } finally { bar.close() }
                }
            }
            current = attachment
            return AutoCloseable {
                if (current === attachment) {
                    current = null
                    attachment.close()
                }
            }
        } catch (_: RuntimeException) {
            try { link.close() } finally { subscription?.close() }
            return null
        }
    }

    override fun close() {
        val attachment = current
        current = null
        try { attachment?.close() } finally {
            waits?.close()
            waits = null
            seat = null
        }
    }
}
