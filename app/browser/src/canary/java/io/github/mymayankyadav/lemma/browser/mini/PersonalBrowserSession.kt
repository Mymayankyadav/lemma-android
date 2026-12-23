package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.BrowserWindows
import io.github.mymayankyadav.lemma.browser.R
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.shell.SharedPersonalTabs
import java.util.UUID

/** In-process routing for the two Activities. Only an opaque, single-use launch ticket crosses an Intent. */
internal object PersonalBrowserSession {
    private const val HANDOFF = "io.github.mymayankyadav.lemma.browser.MINI_HANDOFF"
    private const val WORKSPACE = "io.github.mymayankyadav.lemma.MainActivity"
    private data class Ticket(val nonce: String, val tabId: String)
    private var registry: SharedPersonalTabs? = null
    private var launch: Ticket? = null
    private var returning: String? = null
    private var workspace: ComponentName? = null
    @Volatile private var mini: MiniBrowserKitAdapter? = null

    fun enabled(activity: Activity) = activity.resources.getBoolean(R.bool.lemma_mini_browser_enabled)

    fun registry(activity: Activity): SharedPersonalTabs = registry ?: SharedPersonalTabs(
        activity, "about:blank", runtime = InstalledDriveRuntime.personalRuntime(activity),
    ).also { registry = it }

    fun activeRegistry(): SharedPersonalTabs? = registry
    fun fromButton(id: String) = mini?.fromButton(id) == true

    fun register(adapter: MiniBrowserKitAdapter, activity: Activity) {
        workspace = activity.componentName
        mini = adapter
    }
    fun ownsWatchSession(session: UUID?) = mini?.ownsMiniWatchSession(session) == true
    fun unregister(adapter: MiniBrowserKitAdapter): Boolean {
        if (mini !== adapter) return false
        mini = null
        launch = null
        workspace = null
        return true
    }

    fun openFull(activity: Activity, tabId: String, adjacent: Boolean): Boolean {
        val ticket = Ticket(UUID.randomUUID().toString(), tabId)
        val previous = launch
        launch = ticket
        val intent = Intent(activity, BrowserActivity::class.java).setAction(Intent.ACTION_MAIN).putExtra(HANDOFF, ticket.nonce)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return try {
            // Only a start from this Activity can put the browser beside it.
            if (adjacent) activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT))
            else BrowserWindows.start(activity, intent)
            true
        } catch (_: RuntimeException) {
            if (launch === ticket) launch = previous
            false
        }
    }

    fun takeFull(intent: Intent): String? {
        if (mini == null) return null
        val ticket = launch ?: return null
        if (intent.action != Intent.ACTION_MAIN || intent.data != null || intent.getStringExtra(HANDOFF) != ticket.nonce) return null
        launch = null
        intent.removeExtra(HANDOFF)
        return ticket.tabId
    }

    fun returnWorkspace(activity: Activity, tabId: String): Boolean {
        val previous = returning
        returning = tabId
        return try {
            val owner = workspace ?: ComponentName(activity.packageName, WORKSPACE)
            activity.startActivity(Intent(Intent.ACTION_MAIN).setComponent(owner)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            true
        } catch (_: RuntimeException) {
            returning = previous
            false
        }
    }

    fun takeReturned(): String? = returning.also { returning = null }
    fun parksMiniForFull() { mini?.parkForOrdinaryBrowser() }
    fun beforeFullGuard() { mini?.releaseForFullGuard() }
}
