package io.github.mymayankyadav.lemma.browser.mini

import org.mozilla.geckoview.BasicSelectionActionDelegate
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.SelectionActionDelegate.ACTION_COPY
import org.mozilla.geckoview.GeckoSession.SelectionActionDelegate.FLAG_IS_COLLAPSED
import org.mozilla.geckoview.GeckoSession.SelectionActionDelegate.FLAG_IS_EDITABLE
import org.mozilla.geckoview.GeckoSession.SelectionActionDelegate.FLAG_IS_PASSWORD
import org.mozilla.geckoview.GeckoSession.SelectionActionDelegate.Selection
import java.lang.ref.WeakReference

/** Reads the selection GeckoView is already presenting in its native selection toolbar. */
internal class MiniSelection {
    private var invalidated: WeakReference<Selection>? = null

    fun invalidate(session: GeckoSession?) {
        active(session)?.let { invalidated = WeakReference(it) }
    }

    fun read(session: GeckoSession): String? {
        val selection = active(session) ?: return null
        val blocked = FLAG_IS_COLLAPSED or FLAG_IS_PASSWORD or FLAG_IS_EDITABLE
        if (selection === invalidated?.get() || selection.flags and blocked != 0 || !selection.isActionAvailable(ACTION_COPY)) {
            return null
        }
        return selection.text.takeUnless { it.isBlank() }
    }

    private fun active(session: GeckoSession?): Selection? =
        (session?.selectionActionDelegate as? BasicSelectionActionDelegate)?.selection
}
