package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.ClipDescription
import android.content.Intent
import android.net.Uri
import io.github.mymayankyadav.lemma.browser.features.LemmaCaptures
import io.github.mymayankyadav.lemma.browser.features.bindMenuHooks
import io.github.mymayankyadav.lemma.browser.features.menuMiniIntent
import org.json.JSONObject
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuHost
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuMiniBrowserRequest
import org.lemma.browser.shell.MenuQuote
import org.lemma.browser.shell.MenuRegistry
import org.lemma.browser.shell.MenuTarget
import java.util.concurrent.FutureTask
import java.util.function.Supplier

/** Exercise the Kit's B30 resolution and the actual Personal handoff without opening an external site. */
object A26MenuHooksInstrumentation {
    @JvmStatic fun run(instrumentation: Instrumentation) {
        captureRoutes(instrumentation)
        instrumentation.runOnMainSync { menuActions(instrumentation) }
    }

    private fun menuActions(instrumentation: Instrumentation) {
        val host = MenuHost()
        val registry = MenuRegistry(host)
        val quote = MenuContext(MenuTarget.SELECTION, false, url = "https://example.org/page",
            title = "Source title", quote = "Selected text")
        val link = MenuContext(MenuTarget.LINK, false, url = quote.url, linkUrl = "https://xn--r8jz45g.example/参考")
        val expectedTarget = "https://xn--r8jz45g.example/%E5%8F%82%E8%80%83"
        val cards = mutableListOf<MenuQuote>()
        val launches = mutableListOf<Intent>()
        var canDisplay = true
        val packageName = instrumentation.targetContext.packageName
        val attachment = bindMenuHooks(host, { cards += it }, { request ->
            menuMiniIntent(packageName, request) { canDisplay }?.let(launches::add)
        })
        check(registry.perform(MenuIds.MakeCard, quote))
        val card = cards.single()
        check(card == MenuQuote("Selected text", "https://example.org/page", "Source title"))
        val clip = LemmaCaptures.cardClip(card.quote, card.url, card.title)
        check(clip.getItemAt(0).text.toString() == "Selected text\n\nSource title\n\nhttps://example.org/page")
        check(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        check(!LemmaCaptures.saveToNotes(Activity(), card.quote, card.url, card.title))

        fun takeTicket(): Supplier<*> {
            val intent = launches.single()
            launches.clear()
            check(intent.component?.packageName == packageName)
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
            check(peek.getString("url") == expectedTarget && peek.getString("mode") == mode && peek.getString("from") == "other")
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

    private fun captureRoutes(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, BrowserActivity::class.java)
            .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as BrowserActivity
        val requests = mutableListOf<Intent>()
        var refuse = false
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className != LemmaCaptures.WORKSPACE_ACTIVITY) return null
                if (refuse) throw ActivityNotFoundException("Capture fixture refused the launch")
                requests += intent
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        val quote = " α + β = 2 & 1?\n#✓ % "
        val address = "https://example.org/数学?q=a+b&x=%26#part"
        val title = "Proof & counterexample #1"
        val maximumNote = "a".repeat(2048 - "/notes/new?text=&source=&title=".length)
        instrumentation.addMonitor(monitor)
        try {
            val exercise = FutureTask<Unit> {
                LemmaCaptures.makeCard(activity, quote, address, title)
                check(LemmaCaptures.saveToNotes(activity, quote, address, title))
                check(!LemmaCaptures.saveToNotes(activity, "  ", address, title))
                check(!LemmaCaptures.saveToNotes(activity, "α".repeat(2048), address, title))
                check(LemmaCaptures.saveToNotes(activity, maximumNote, "", ""))
                check(!LemmaCaptures.saveToNotes(activity, maximumNote + "a", "", ""))
                refuse = true
                check(!LemmaCaptures.saveToNotes(activity, quote, address, title))
            }
            instrumentation.runOnMainSync(exercise)
            exercise.get()
            check(requests.size == 3)
            val boundary = checkNotNull(requests.last().data?.encodedFragment)
            check(boundary.length == 2048)
            check(Uri.parse(boundary).getQueryParameter("text") == maximumNote)
            val routes = requests.take(2).map { intent ->
                check(intent.action == Intent.ACTION_VIEW)
                check(intent.component?.packageName == context.packageName)
                val data = checkNotNull(intent.data)
                check(data.scheme == "https" && data.authority == "mymayankyadav.github.io")
                check(data.path == "/lemma/" && data.query == null)
                val route = Uri.parse(checkNotNull(data.encodedFragment))
                check(route.getQueryParameter("source") == address && route.getQueryParameter("title") == title)
                route
            }
            val (card, note) = routes
            check(card.path == "/cards" && card.queryParameterNames == setOf("new", "front", "back", "source", "title"))
            check(card.getQueryParameter("new") == "1" && card.getQueryParameter("front") == quote)
            check(card.getQueryParameter("back") == "")
            check(note.path == "/notes/new" && note.queryParameterNames == setOf("text", "source", "title"))
            check(note.getQueryParameter("text") == quote)
        } finally {
            instrumentation.removeMonitor(monitor)
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }
}
