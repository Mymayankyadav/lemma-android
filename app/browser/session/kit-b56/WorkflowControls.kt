package io.github.mymayankyadav.lemma.browser.journey

import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.tabs.*
import org.lemma.browser.shell.companion.drive.*

/** Native assertions from the current authenticated editor. Session IDs and grants never enter a route. */
internal data class ControlLease(
    val owner: WorkflowOwner, val run: String, val step: String, val resource: String, val tab: DriveTabBinding,
    val selectionRevision: Long, val epoch: Long, val version: Long, val expiresAtElapsed: Long,
)

/** B56 asks this object for a fresh projection on every tap. B53 separately checks the native tab and page. */
internal class WorkflowControls(private val elapsed: () -> Long) : DriveWorkflowHost {
    private class Attachment(
        val editor: DriveWorkflowHost, val observations: DriveObservationHost, val lease: () -> ControlLease?,
        val navigate: (String, () -> Unit) -> Unit, val stop: () -> Unit,
    )
    private var active: Attachment? = null
    private var revoke: (() -> Unit)? = null

    fun attach(editor: DriveWorkflowHost, observations: DriveObservationHost, lease: () -> ControlLease?,
               navigate: (String, () -> Unit) -> Unit, stop: () -> Unit): AutoCloseable {
        check(active == null)
        val attached = Attachment(editor, observations, lease, navigate, stop)
        active = attached
        return AutoCloseable {
            if (active === attached) {
                active = null
                val listener = revoke
                revoke = null
                listener?.invoke()
            }
        }
    }

    private class State(val attachment: Attachment, val selection: WorkflowSelection, val run: WorkflowRun)

    private fun state(): State? = runCatching {
        val link = active ?: return null
        val auth = link.lease() ?: return null
        val editor = link.editor
        if (!editor.workflowsEnabled() || !editor.runtimeAvailable() || !link.observations.workflowsEnabled() ||
            link.observations.taskId != auth.owner.taskId || elapsed() >= auth.expiresAtElapsed ||
            auth.epoch < 0 || auth.version < 0 || auth.selectionRevision < 0 ||
            WorkflowRoute.run(auth.owner.taskId, auth.run) == null) return null
        val selection = editor.selection() ?: return null
        val run = editor.editorRun() ?: return null
        val selected = selection.current ?: return null
        if (selection.owner != auth.owner || selection.runId != auth.run || run.id != auth.run ||
            run.owner != auth.owner || selection.revision != auth.selectionRevision ||
            run.revision != auth.version || run.phase in setOf(WorkflowPhase.STOPPED, WorkflowPhase.COMPLETED) ||
            selected.taskId != auth.owner.taskId || selected.generation != auth.owner.generation ||
            selected.stepId != auth.step || selected.resourceId != auth.resource || selected.tab != auth.tab ||
            selected.expiresAtMillis > auth.expiresAtElapsed || elapsed() >= selected.expiresAtMillis ||
            link.observations.current() != selected || active !== link || link.lease() != auth) return null
        if (run.binding != selected && (run.phase != WorkflowPhase.PAUSED ||
                run.binding.stepId != selected.stepId || run.binding.resourceId != selected.resourceId ||
                run.binding.tab.profile != selected.tab.profile)) return null
        State(link, selection, run)
    }.getOrNull()

    override fun workflowsEnabled() = state() != null
    override fun runtimeAvailable() = state() != null
    override fun selection() = state()?.selection
    override fun editorRun() = state()?.run
    override fun history(): List<WorkflowHistoryItem> {
        val view = state() ?: return emptyList()
        if (!view.selection.ownerMayDraft || view.selection.captureWindow.isNullOrBlank()) return emptyList()
        return view.attachment.editor.history()
    }

    override fun openRun(run: WorkflowRun, returned: () -> Unit) {
        val view = state()?.takeIf { it.run == run } ?: return
        val route = WorkflowRoute.run(run.owner.taskId, run.id) ?: return
        var spent = false
        view.attachment.navigate(route) {
            val live = state()
            if (!spent && live?.attachment === view.attachment && live.run == run && live.selection == view.selection) {
                spent = true
                returned()
            }
        }
    }

    override fun pause(run: WorkflowRun) {
        val view = state()?.takeIf { it.run == run && run.phase != WorkflowPhase.PAUSED } ?: return
        view.attachment.editor.pause(run)
    }

    override fun resumeOnCurrentTab(run: WorkflowRun, current: DriveObservationBinding) {
        val view = state()?.takeIf { it.run == run && run.phase == WorkflowPhase.PAUSED &&
            it.selection.resumeAllowed && it.selection.current == current } ?: return
        view.attachment.editor.resumeOnCurrentTab(run, current)
    }

    override fun stop(run: WorkflowRun) {
        val view = state()?.takeIf { it.run == run } ?: return
        // The native A42 Stop owns both the immediate fence and later OS-L70 synchronization.
        view.attachment.stop()
    }

    override fun draftFromHistory(selection: WorkflowSelection, orderedIds: List<String>) {
        val view = state()?.takeIf { it.selection == selection && selection.ownerMayDraft } ?: return
        val window = selection.captureWindow?.takeIf { it.isNotBlank() } ?: return
        if (orderedIds.size !in 1..24 || orderedIds.toSet().size != orderedIds.size) return
        val entries = history().filter { it.owner == selection.owner && it.window == window && it.id in orderedIds }
        if (entries.map { it.sequence }.distinct().size != orderedIds.size ||
            entries.sortedBy { it.sequence }.map { it.id } != orderedIds ||
            entries.any { it.sensitive || !it.optedIn || !it.eligible || it.profile != DriveTabProfile.PERSONAL } ||
            state()?.attachment !== view.attachment) return
        view.attachment.editor.draftFromHistory(selection, orderedIds.toList())
    }

    /** One B53 observation controller per native seat. A retired run cannot keep a pending read. */
    fun observationHost(task: String): DriveObservationHost = object : DriveObservationHost {
        override val taskId = task
        private fun live() = state()?.takeIf { it.run.owner.taskId == task && it.run.phase != WorkflowPhase.PAUSED }
        override fun workflowsEnabled() = live() != null
        override fun current() = live()?.selection?.current
        override fun onInvalidated(listener: () -> Unit): AutoCloseable {
            val link = checkNotNull(live()).attachment
            revoke = listener
            val handle = link.observations.onInvalidated(listener)
            return AutoCloseable {
                if (revoke === listener) revoke = null
                handle.close()
            }
        }
        override fun permitsAction(binding: DriveObservationBinding, step: DriveStep): Boolean {
            val view = live()?.takeIf { it.selection.current == binding } ?: return false
            return view.attachment.observations.permitsAction(binding, step)
        }
        override fun bindRenewed(binding: DriveObservationBinding, original: DriveStep, renewed: DriveStep): Boolean {
            val view = live()?.takeIf { it.selection.current == binding } ?: return false
            return view.attachment.observations.bindRenewed(binding, original, renewed)
        }
    }
}
