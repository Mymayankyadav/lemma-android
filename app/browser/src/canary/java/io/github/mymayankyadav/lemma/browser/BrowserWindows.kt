package io.github.mymayankyadav.lemma.browser

import android.content.Context
import android.content.Intent
import java.util.function.Consumer

/**
 * The browser has one Personal window. Android can still make a second one: in a task that is not the browser's, above
 * the open window, or above an older window that it has not rebuilt yet. The one that is not needed passes its request
 * on once and closes, so a request opens in one window and only once. Main thread only.
 */
internal object BrowserWindows {
    interface Window {
        val context: Context

        /** -1 once Android has taken the window out of its task. */
        val task: Int

        /** The first window of its task. */
        val first: Boolean

        /** False in the task of another app or of Lemma's workspace. */
        val inBrowserTask: Boolean

        fun start(intent: Intent)

        fun close()
    }

    private var open: Window? = null
    private var taker: Consumer<Intent>? = null

    /**
     * The request that a new [window] has to carry out. Null means that it has closed. A [rebuilt] window carried out
     * its request before Android closed it: it only comes back, unless another window is open by now.
     */
    fun created(window: Window, launch: Intent, rebuilt: Boolean): Intent? {
        val kept = BrowserRequest.take(launch)
        val request = kept?.intent ?: launch
        // Android can clear the task for this start. The older window then hears of it only later.
        val other = open?.takeUnless { it.task == -1 || !rebuilt && window.first && it.task == window.task }
        val needed = other == null && (rebuilt || window.inBrowserTask)
        if (needed || (!rebuilt && kept?.passedOn == true)) {
            open = window
            taker = Consumer<Intent> { window.start(forward(it)) }.also(BrowserEntry::windowOpened)
            return if (rebuilt) Intent(Intent.ACTION_MAIN) else request
        }
        // It closes first. Android would otherwise find this window again and give it the request.
        window.close()
        if (!rebuilt) BrowserEntry.start(window.context, BrowserRequest.keep(window.context, request, true))
        return null
    }

    /** From the window itself, Android finds it behind the others of its task on every version. NEW_TASK would hinder that. */
    private fun forward(intent: Intent) = intent.apply {
        flags = flags and Intent.FLAG_ACTIVITY_NEW_TASK.inv() or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }

    /** The request of a later start of the open window. */
    fun startedAgain(launch: Intent): Intent = BrowserRequest.take(launch)?.intent ?: launch

    /** [BrowserEntry.start] for the other packages of the browser. */
    fun start(context: Context, intent: Intent) = BrowserEntry.start(context, intent)

    /** Before the window finishes, and when Android destroys it. */
    fun closed(window: Window) {
        if (open !== window) return
        taker?.let(BrowserEntry::windowClosed)
        taker = null
        open = null
    }
}
