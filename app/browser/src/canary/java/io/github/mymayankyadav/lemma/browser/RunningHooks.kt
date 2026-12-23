package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import org.lemma.browser.approvals.look.LineServices
import org.lemma.browser.approvals.look.PullAside
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.omnibox.BrowserChromePreferences

/** The WebView and browser both read the owner's choice. No page itself can install a callback. */
internal object RunningHooks {
    fun enabled(context: Context) = BrowserChromePreferences(context).lineLook

    fun preview(activity: Activity, shell: ManualTabView, id: String): Bitmap? {
        if (!enabled(activity) || !activity.hasWindowFocus() || !shell.isShown) return null
        return shell.personalPreview(id)
    }

    fun install(onLeave: (Activity) -> Boolean) {
        PrivateTabsActivity.onLeave = onLeave
    }

    fun bind(activity: BrowserActivity, host: ManualTabView, putAside: () -> Unit, followMotion: (Float) -> Unit,
             releaseMotion: (Float) -> Unit, back: () -> Boolean): Boolean {
        if (!enabled(activity)) {
            host.canShowPersonalPreview = null
            host.onLeavePersonal = null
            host.services = LineServices()
            return false
        }
        host.canShowPersonalPreview = { activity.allowsPersonalPreview(host) }
        host.onLeavePersonal = back
        val pull = object : PullAside {
            override fun follow(way: Float) = followMotion(way)
            override fun release(speed: Float) = releaseMotion(speed)
        }
        host.services = LineServices(putAside = putAside, pullAside = pull)
        return true
    }
}
