package io.github.mymayankyadav.lemma.browser.journey

import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.activity.LocalSites

/** The auth session and the Drive session have different identities. Never substitute one for the other. */
internal object ActiveJourney {
    fun workflows(owner: String): JourneyAccess.Grant? {
        if (!InstalledJourneySources.ready()) return null
        val identity = LocalSites.installed?.active()?.takeIf { it.owner == owner } ?: return null
        val now = SystemClock.elapsedRealtime()
        return JourneyAccess.active(owner, identity.session, now)?.takeIf {
            JourneyAccess.workflows(owner, identity.session, now)
        }
    }
}
