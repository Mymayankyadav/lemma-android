package io.github.mymayankyadav.lemma.browser.features

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.BrowserEntry

/** External callers can request display only. Neither referrers nor extras reach the browser. */
class DriveInboxActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState != null || intent.action != Intent.ACTION_VIEW) return
            val route = DriveInboxRoute.parse(intent.dataString) ?: return
            setIntent(Intent())
            pending = route to (SystemClock.elapsedRealtime() + 10_000L)
            if (!BrowserEntry.open(this, null)) pending = null
        } finally { finish() }
    }

    companion object {
        private var pending: Pair<DriveInboxRoute, Long>? = null
        internal fun take(): DriveInboxRoute? {
            val item = pending ?: return null
            pending = null
            return item.first.takeIf { SystemClock.elapsedRealtime() < item.second }
        }
    }
}
