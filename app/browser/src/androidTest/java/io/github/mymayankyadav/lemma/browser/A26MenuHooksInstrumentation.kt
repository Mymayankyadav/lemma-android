package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipDescription
import android.content.Intent
import io.github.mymayankyadav.lemma.browser.features.LemmaCaptures
import io.github.mymayankyadav.lemma.browser.features.bindMenuHooks
import io.github.mymayankyadav.lemma.browser.features.openMenuMini
import org.json.JSONObject
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuHost
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuMiniBrowserRequest
import org.lemma.browser.shell.MenuQuote
import org.lemma.browser.shell.MenuRegistry
import org.lemma.browser.shell.MenuTarget
import java.util.function.Supplier

/** Exercise the Kit's B30 resolution and the actual Personal handoff without opening an external site. */
object A26MenuHooksInstrumentation {
    @JvmStatic fun run(instrumentation: Instrumentation) = instrumentation.runOnMainSync {
        val host = MenuHost()
        val registry = MenuRegistry(host)
        val quote = MenuContext(MenuTarget.SELECTION, false, url = "https://example.org/page",
            title = "Source title", quote = "Selected text")
        val link = MenuContext(MenuTarget.LINK, false, url = quote.url, linkUrl = "https://xn--r8jz45g.example/参考")
        val expectedTarget = "https://xn--r8jz45g.example/%E5%8F%82%E8%80%83"
        val cards = mutableListOf<MenuQuote>()
        val launches = mutableListOf<Intent>()
        var canDisplay = true
        val owner = object : Activity() {
            override fun getPackageName() = instrumentation.targetContext.packageName
            override fun startActivity(intent: Intent) { launches += intent }
        }
        val attachment = bindMenuHooks(host, { cards += it }, { openMenuMini(owner, it) { canDisplay } })
        check(registry.perform(MenuIds.MakeCard, quote))
        val card = cards.single()
        check(card == MenuQuote("Selected text", "https://example.org/page", "Source title"))
        val clip = LemmaCaptures.cardClip(card.quote, card.url, card.title)
        check(clip.getItemAt(0).text.toString() == "Selected text\n\nSource title\n\nhttps://example.org/page")
        check(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        check(!LemmaCaptures.saveToNotes(owner, card.quote, card.url, card.title))

        fun takeTicket(): Supplier<*> {
            val intent = launches.single()
            launches.clear()
            check(intent.component?.packageName == owner.packageName)
            check(intent.component?.className == LemmaCaptures.WORKSPACE_ACTIVITY)
            val action = checkNotNull(intent.action)
            check(intent.data == null && intent.extras?.keySet() == setOf(action))
            val ticket = checkNotNull(intent.extras?.getBinder(action))
            check(ticket.interfaceDescriptor == action)
            return ticket as Supplier<*>
        }

        for ((id, mode) in listOf(MenuIds.OpenLinkInMiniBrowser to "dock", MenuIds.PreviewLink to "float")) {
            check(registry.perform(id, link))
            val ticket = takeTicket()
            val peek = ticket.get() as JSONObject
            check(peek.getString("url") == expectedTarget && peek.getString("mode") == mode)
            check(ticket.get() == null)
        }
        check(registry.perform(MenuIds.OpenPageInMiniBrowser, quote.copy(target = MenuTarget.PAGE, quote = null)))
        check((takeTicket().get() as JSONObject).getString("url") == quote.url)

        check(registry.perform(MenuIds.PreviewLink, link))
        val guarded = takeTicket()
        canDisplay = false
        check(guarded.get() == null)
        canDisplay = true
        check(guarded.get() == null)

        check(!registry.perform(MenuIds.MakeCard, quote.copy(isPrivate = true)))
        check(!registry.perform(MenuIds.OpenLinkInMiniBrowser, link.copy(isPrivate = true)))
        check(!registry.perform(MenuIds.PreviewLink, link.copy(isPrivate = true)))
        check(!registry.perform(MenuIds.PreviewLink, link.copy(linkUrl = "javascript:alert(1)")))
        check(launches.isEmpty() && cards.size == 1)

        val replacement: (MenuMiniBrowserRequest) -> Unit = { error("Unused replacement") }
        host.openInMiniBrowser = replacement
        attachment.close()
        check(host.makeCard == null && host.openInMiniBrowser === replacement)
        val next = bindMenuHooks(host, { cards += it }, null)
        attachment.close()
        check(registry.perform(MenuIds.MakeCard, quote) && cards.size == 2)
        next.close()
        check(host.makeCard == null && host.openInMiniBrowser === replacement)
        val last = bindMenuHooks(host, {}, {})
        last.close()
        check(host.makeCard == null && host.openInMiniBrowser == null)
    }
}
