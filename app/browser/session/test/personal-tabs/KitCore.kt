@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package org.lemma.browser.core

import android.content.Context
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession

/** Stands in for the engine and the profiles only. [BrowserPage] is the Kit's own. */
enum class BrowserProfile { Personal, Private }

internal object BrowserRuntime {
    private val runtime = GeckoRuntime()
    fun engine(context: Context, profile: BrowserProfile) = runtime
    fun newSession(context: Context, profile: BrowserProfile) = GeckoSession()
    fun requireUiThread() {}
    fun takePersonalDriveSession(context: Context, session: GeckoSession): BrowserPage.PersonalState? = null
    fun confirmPrivateFixtureBlock(context: Context, session: GeckoSession, origin: String, onResult: (Boolean) -> Unit) {}
}

internal object RetiredPageMapPorts { fun drainInstalled(runtime: GeckoRuntime, session: GeckoSession) {} }

class ProfileManager(context: Context) {
    fun openPersonal(context: Context, uri: String, events: BrowserPage.Events, restoring: Boolean = false): BrowserPage {
        failNext?.let { failNext = null; throw it }
        return BrowserPage(context, BrowserProfile.Personal, uri, events, restoring)
    }
    fun adoptPersonal(context: Context, session: GeckoSession, events: BrowserPage.Events): BrowserPage? = null

    companion object { var failNext: RuntimeException? = null }
}
