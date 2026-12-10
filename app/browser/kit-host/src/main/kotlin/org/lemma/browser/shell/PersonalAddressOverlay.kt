package org.lemma.browser.shell

import android.app.Activity
import android.content.Intent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import org.lemma.browser.shell.history.HistoryStore
import org.lemma.browser.shell.mini.MiniOmniboxRequest
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.omnibox.OmniboxHostHooks
import org.lemma.browser.shell.omnibox.OmniboxOverlay
import org.lemma.browser.shell.omnibox.OmniboxTab

/** Mounts the shared B28 omnibox in the mini window with the host's live Personal tab list. */
object PersonalAddressOverlay {
    fun open(activity: Activity, parent: FrameLayout, request: MiniOmniboxRequest, tabs: () -> List<OmniboxTab>): AutoCloseable {
        val preferences = BrowserChromePreferences(activity)
        val overlay = OmniboxOverlay(
            activity, privateMode = false, preferences = preferences, history = HistoryStore.personal(activity), tabs = tabs,
            navigate = { request.navigate(it) }, selectTab = { request.selectTab(it) }, onDismiss = request.dismiss,
            share = { address ->
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, address)
                runCatching { activity.startActivity(Intent.createChooser(intent, null)) }
            },
        )
        request.ask?.let { open -> overlay.setHostHooks(OmniboxHostHooks(onAsk = { open() })) }
        parent.addView(overlay.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        overlay.show(request.address, preferences.addressBarPosition)
        return AutoCloseable {
            overlay.close()
            parent.removeView(overlay.view)
        }
    }
}
