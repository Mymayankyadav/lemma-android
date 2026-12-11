package io.github.mymayankyadav.lemma.browser.features

import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBinding
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import org.lemma.browser.shell.media.MediaSaveAttachment
import org.lemma.browser.shell.media.MediaSaveHooks

internal fun installMediaAndProvenance(c: BrowserFeatureContext): AutoCloseable {
    val media = MediaSaveAttachment(c.activity, c.shell, MediaSaveHooks())
    val main = Handler(Looper.getMainLooper())
    var provenance: BrowserProvenanceMount? = null
    var foreground = false
    val checkBinding = object : Runnable {
        override fun run() {
            if (!foreground) return
            val activity = c.activity as? BrowserActivity ?: return
            val gateway = AndroidLifeGateway.instance()
            val account = if (Build.VERSION.SDK_INT >= 30 && gateway?.siteAccessEnabled() == true)
                SiteAccessBinding.personalAccount() else null
            if (provenance?.belongsTo(account) != true) {
                provenance?.close()
                provenance = null
                if (account != null && gateway != null && c.shell.tabGroups != null) {
                    provenance = BrowserProvenanceMount(c, account, gateway.siteAccessLease(account.connection),
                        gateway::provenanceStopFence) { activity.provenanceTab(c) }
                }
            }
            provenance?.update()
            main.postDelayed(this, 200)
        }
    }
    fun foreground(value: Boolean) {
        media.setForeground(value)
        if (foreground == value) return
        foreground = value
        main.removeCallbacks(checkBinding)
        if (value) checkBinding.run() else {
            provenance?.close()
            provenance = null
        }
    }
    c.mediaForeground = ::foreground
    c.stopProvenance = { provenance?.stop() }
    return AutoCloseable {
        c.mediaForeground = null
        c.stopProvenance = null
        main.removeCallbacks(checkBinding)
        foreground = false
        try { provenance?.close() } finally { media.close() }
    }
}
