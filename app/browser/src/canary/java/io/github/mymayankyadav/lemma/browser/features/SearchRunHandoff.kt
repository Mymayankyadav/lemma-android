package io.github.mymayankyadav.lemma.browser.features

import android.content.Context
import android.os.Looper
import io.github.mymayankyadav.lemma.browser.BrowserEntry
import io.github.mymayankyadav.lemma.browser.drive.workflow.SearchRun
import java.lang.ref.WeakReference

/** No exported Android entry point or saved intent. A stopped process falls back to the web run page. */
object SearchRunHandoff {
    private var active = WeakReference<DriveTaskController>(null)

    internal fun attach(controller: DriveTaskController) { active = WeakReference(controller) }
    internal fun detach(controller: DriveTaskController) {
        if (active.get() === controller) active.clear()
    }

    @JvmStatic fun available() = Looper.myLooper() == Looper.getMainLooper() &&
        active.get()?.searchAvailable() == true

    @JvmStatic fun open(context: Context, owner: String, task: String, run: String): Boolean {
        if (!available()) return false
        val controller = active.get() ?: return false
        val link = runCatching { SearchRun(task, run) }.getOrNull() ?: return false
        return controller.offerSearchRun(owner, link) { BrowserEntry.open(context, null) }
    }
}
