package io.github.mymayankyadav.lemma.browser.journey

import org.lemma.browser.agent.tabs.DriveSignalKind
import org.lemma.browser.agent.tabs.DriveWait
import org.lemma.browser.core.resources.LocalOperation
import org.lemma.browser.core.resources.LocalResourceTabs
import org.lemma.browser.core.resources.LocalResourceType
import org.lemma.browser.shell.companion.drive.DriveWorkflowLink

/** The build first verifies the exact pinned checkout and patch. Check the linked APIs with no grant. */
internal object JourneyKitCheck {
    fun linked(historyAndSiteRegistered: Boolean) = runCatching {
        if (!historyAndSiteRegistered || DriveWait.PageReady.kind != DriveSignalKind.PAGE_READY) return false
        if (!LocalResourceType.PDF.operations.contains(LocalOperation.PAGE) ||
            !LocalResourceType.VIDEO.operations.contains(LocalOperation.SEEK)) return false
        LocalResourceTabs().use { tabs ->
            val host = WorkflowControls { 0L }
            val link = DriveWorkflowLink(host, { null }, { 0L }, tabs::availability)
            tabs.snapshots().isEmpty() && !host.runtimeAvailable() && link.status() == null
        }
    }.getOrDefault(false)
}
