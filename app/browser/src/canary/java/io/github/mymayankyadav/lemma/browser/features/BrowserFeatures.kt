package io.github.mymayankyadav.lemma.browser.features

import android.app.Activity
import android.net.Uri
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.SharedPersonalTabs
import org.lemma.browser.shell.companion.CompanionFilePicker

internal class BrowserFeatureContext(
    val activity: Activity,
    val shell: ManualTabView,
    val pickFile: (CompanionFilePicker, (Uri?) -> Unit) -> Unit,
    val personalTabs: SharedPersonalTabs?,
) {
    var mediaForeground: ((Boolean) -> Unit)? = null
}

internal object BrowserFeatures {
    /** The B29 tab-group controller exists throughout the lifetime of a Personal shell, including a blank tab. */
    fun attach(c: BrowserFeatureContext): AutoCloseable {
        if (c.shell.tabGroups == null) return AutoCloseable {}
        val handles = ArrayDeque<AutoCloseable>(3)
        val attachment = AutoCloseable {
            var firstFailure: Exception? = null
            while (handles.isNotEmpty()) {
                try {
                    handles.removeLast().close()
                } catch (failure: Exception) {
                    if (firstFailure == null) firstFailure = failure else firstFailure.addSuppressed(failure)
                }
            }
            firstFailure?.let { throw it }
        }
        try {
            handles.addLast(installCompanion(c))
            handles.addLast(installMenuHooks(c))
            handles.addLast(installMediaAndProvenance(c))
        } catch (failure: Exception) {
            try { attachment.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
        return attachment
    }
}
