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
    var stopProvenance: (() -> Unit)? = null
    var mediaForeground: ((Boolean) -> Unit)? = null
}

internal object BrowserFeatures {
    /** The B29 tab-group controller exists throughout the lifetime of a Personal shell, including a blank tab. */
    fun attach(c: BrowserFeatureContext): AutoCloseable {
        if (c.shell.tabGroups == null) return AutoCloseable {}
        return attachInOrder({ installCompanion(c) }, { installMenuHooks(c) }, { installMediaAndProvenance(c) })
    }
}

/** Unmount every installed feature, including earlier features when a later installer fails. */
internal fun attachInOrder(vararg installers: () -> AutoCloseable): AutoCloseable {
    val handles = ArrayDeque<AutoCloseable>(installers.size)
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
        for (install in installers) handles.addLast(install())
    } catch (failure: Exception) {
        try { attachment.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
        throw failure
    }
    return attachment
}
