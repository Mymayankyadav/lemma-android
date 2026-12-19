package io.github.mymayankyadav.lemma.browser.journey

import io.github.mymayankyadav.lemma.browser.drive.AndroidWorkflowHost
import io.github.mymayankyadav.lemma.browser.drive.WorkflowRuntime
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowBinding
import org.lemma.browser.approvals.GeckoDriveSeat
import org.lemma.browser.shell.companion.drive.DriveTaskCompanionHost

/** The older approved Kit has no controls or selected-step observations. Leave Drive untouched. */
@Suppress("UNUSED_PARAMETER")
internal class InstalledWorkflowKit : AutoCloseable {
    fun prepare(host: DriveTaskCompanionHost) = Unit
    fun mount(host: DriveTaskCompanionHost, seat: GeckoDriveSeat, runtime: WorkflowRuntime,
              owner: AndroidWorkflowHost, target: WorkflowBinding): AutoCloseable? = null
    override fun close() = Unit
}
