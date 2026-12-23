package io.github.mymayankyadav.lemma.browser.features

import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.BrowserEntry
import io.github.mymayankyadav.lemma.browser.mini.PersonalBrowserSession
import org.json.JSONObject
import org.lemma.browser.shell.MenuHost
import org.lemma.browser.shell.MenuMiniBrowserRequest
import org.lemma.browser.shell.MenuQuote
import org.lemma.browser.shell.MenuTarget
import java.util.function.BooleanSupplier
import java.util.function.Supplier

private const val OPEN_MENU_MINI = "io.github.mymayankyadav.lemma.browser.OPEN_MENU_MINI"

internal fun installMenuHooks(c: BrowserFeatureContext): AutoCloseable {
    val activity = c.activity as? BrowserActivity
    val tabs = c.personalTabs
    val openMini: ((MenuMiniBrowserRequest) -> Unit)? =
        if (activity != null && tabs != null && PersonalBrowserSession.enabled(activity)) {
            { request -> openMenuMini(activity, request) { tabs.canDisplay } }
        } else null
    return bindMenuHooks(c.shell.menuHost, { quote ->
        LemmaCaptures.makeCard(c.activity, quote.quote, quote.url, quote.title)
    }, openMini)
}

internal fun bindMenuHooks(
    host: MenuHost,
    makeCard: (MenuQuote) -> Unit,
    openMini: ((MenuMiniBrowserRequest) -> Unit)?,
): AutoCloseable {
    host.makeCard = makeCard
    if (openMini != null) host.openInMiniBrowser = openMini
    var closed = false
    return AutoCloseable {
        if (closed) return@AutoCloseable
        closed = true
        if (host.makeCard === makeCard) host.makeCard = null
        if (openMini != null && host.openInMiniBrowser === openMini) host.openInMiniBrowser = null
    }
}

private fun openMenuMini(activity: BrowserActivity, request: MenuMiniBrowserRequest, canDisplay: BooleanSupplier) {
    val intent = menuMiniIntent(activity.packageName, request, canDisplay) ?: return
    activity.openMenuMini {
        try {
            activity.startActivity(intent)
            true
        } catch (_: RuntimeException) {
            Toast.makeText(activity, "The mini browser couldn’t open.", Toast.LENGTH_SHORT).show()
            false
        }
    }
}

internal fun menuMiniIntent(packageName: String, request: MenuMiniBrowserRequest, canDisplay: BooleanSupplier): Intent? {
    if (request.context.isPrivate || !canDisplay.asBoolean) return null
    val address = when (request.context.target) {
        MenuTarget.LINK -> request.context.linkUrl
        MenuTarget.PAGE -> request.context.url
        else -> null
    }
    val target = BrowserEntry.canonicalWebAddress(address) ?: return null
    val peek = JSONObject().put("url", target).put("mode", if (request.preview) "float" else "dock").put("from", "other")
    // Only the Binder crosses the Activity handoff. The Personal address stays in this process.
    val ticket = MenuMiniTicket(peek, canDisplay)
    return Intent(OPEN_MENU_MINI).setClassName(packageName, LemmaCaptures.WORKSPACE_ACTIVITY)
        .putExtras(Bundle().apply { putBinder(OPEN_MENU_MINI, ticket) })
        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}

/** A fresh gesture is required after a ticket is consumed, including a refused guarded transfer. */
internal class MenuMiniTicket(
    private var request: JSONObject?,
    private val canDisplay: BooleanSupplier,
) : Binder(), Supplier<JSONObject?> {
    init { attachInterface(null, OPEN_MENU_MINI) }

    override fun get(): JSONObject? {
        val next = request
        request = null
        return next?.takeIf { canDisplay.asBoolean }
    }
}
