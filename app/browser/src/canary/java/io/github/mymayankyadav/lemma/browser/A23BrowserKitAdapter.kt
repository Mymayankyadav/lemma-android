package io.github.mymayankyadav.lemma.browser

import android.content.Context
import org.json.JSONArray
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.shell.omnibox.Suggestion
import org.lemma.browser.shell.omnibox.SuggestionAction
import org.lemma.browser.shell.omnibox.SuggestionProvider
import org.lemma.browser.shell.omnibox.SuggestionScope
import org.lemma.browser.shell.settings.BrowserPreferences
import org.lemma.browser.shell.settings.SearchEngine
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.Method
import java.net.HttpURLConnection
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

internal object A23BrowserKitAdapter {
    // The B34 entry only opens a Hand-off draft. Its own Send control owns transport.
    private fun interface CompanionHandoff {
        fun open(text: String?, jpeg: ByteArray?): Boolean
    }

    private val companion by lazy { shellMethod("openCompanionHandoff", String::class.java, ByteArray::class.java) }

    val hasCompanion: Boolean get() = companion != null

    fun interface HandoffInvocation {
        fun invoke(method: Method, receiver: Any, arguments: Array<Any?>): Any?
    }

    fun openCompanion(shell: ManualTabView, text: String?, jpeg: ByteArray?): Boolean =
        openCompanion(shell, text, jpeg) { method, receiver, arguments -> method.invoke(receiver, *arguments) }

    fun openCompanion(shell: ManualTabView, text: String?, jpeg: ByteArray?, invocation: HandoffInvocation): Boolean {
        val entry = companion ?: return false
        val handoff = CompanionHandoff { draftText, draftImage ->
            invocation.invoke(entry, shell, arrayOf(draftText, draftImage)) == true
        }
        return handoff.open(text, jpeg)
    }

    fun openSettings(shell: ManualTabView): Boolean {
        shell.showBrowserSettings()
        return true
    }

    private fun shellMethod(name: String, vararg types: Class<*>) = try {
        ManualTabView::class.java.getMethod(name, *types)
    } catch (_: NoSuchMethodException) {
        null
    }

    // Older installations may still carry an explicit opt-out in the separate B32 preference file.
    private fun legacyPreferences(context: Context) = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE).all

    fun suggestionsEnabled(context: Context): Boolean {
        val enabled = BrowserPreferences.from(context)[BrowserPreferences.SearchSuggestions]
        val legacy = legacyPreferences(context)
        val stored = legacy["browser.preference.searchSuggestions"] ?: legacy["searchSuggestions"] ?: legacy["suggestionsEnabled"]
        return NativeSearchPolicy.suggestionsEnabled(stored, enabled)
    }

    fun suggestionEngine(context: Context): String? {
        val selected = BrowserPreferences.from(context)[BrowserPreferences.SearchEngine] as? SearchEngine.BuiltIn ?: return null
        val chrome = context.getSharedPreferences(BrowserChromePreferences.FILE_NAME, Context.MODE_PRIVATE)
        val stored = chrome.all[BrowserChromePreferences.KEY_SEARCH_ENGINE] ?: legacyPreferences(context).let {
            it["browser.preference.searchEngine"] ?: it["searchEngine"]
        }
        // The Kit defaults an unrecognized engine to Google for navigation. Never send suggestions for that choice.
        return selected.engine.name.takeIf { stored == null || (stored as? String)?.trim().equals(it, ignoreCase = true) }
    }

    fun engineSuggestions(
        context: Context, query: String, limit: Int, budget: BrowserSearchBudget, reply: (Result<List<String>>) -> Unit,
    ) {
        val engine = suggestionEngine(context) ?: return reply(Result.success(emptyList()))
        val provider = EngineSuggestions(engine, budget) { suggestionsEnabled(context) && suggestionEngine(context) == engine }
        suspend { provider.suggest(query, limit) }.startCoroutine(object : Continuation<List<Suggestion>> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<List<Suggestion>>) = reply(result.map { rows ->
                rows.mapNotNull { (it.action as? SuggestionAction.Search)?.query }
            })
        })
    }

    @JvmStatic
    fun parseSuggestions(body: String, limit: Int): List<String> {
        val response = JSONArray(body)
        val openSearch = response.optJSONArray(1)
        val rows = openSearch ?: response
        return (0 until rows.length()).asSequence()
            .mapNotNull { index ->
                if (openSearch != null) rows.opt(index) as? String else rows.optJSONObject(index)?.opt("phrase") as? String
            }
            .map { it.trim() }
            .filter { it.length in 1..512 && it.none(Char::isISOControl) }
            .distinct().take(limit.coerceAtLeast(0)).toList()
    }

    private class EngineSuggestions(
        private val engine: String, private val budget: BrowserSearchBudget, private val enabled: () -> Boolean,
    ) : SuggestionProvider {
        override val id = "web"
        override val scope = SuggestionScope.WEB

        override suspend fun suggest(query: String, limit: Int): List<Suggestion> {
            val address = NativeSearchPolicy.suggestionUri(true, enabled(), engine, query) ?: return emptyList()
            if (!mayFetch()) return emptyList()
            val body = request(address) ?: return emptyList()
            if (!mayFetch()) return emptyList()
            return parseSuggestions(body, limit).map { Suggestion(it, it, SuggestionAction.Search(it)) }
        }

        private fun mayFetch() = budget.canWork() && !Thread.currentThread().isInterrupted && enabled()

        private fun request(address: URI): String? {
            val connection = address.toURL().openConnection() as HttpsURLConnection
            try {
                val remaining = budget.remainingMillis()
                if (remaining == 0 || !mayFetch()) return null
                connection.connectTimeout = remaining
                connection.readTimeout = remaining
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept", "application/json")
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                connection.inputStream.use { input ->
                    while (mayFetch()) {
                        val left = budget.remainingMillis()
                        if (left == 0) return null
                        connection.readTimeout = left
                        val count = input.read(buffer)
                        if (count < 0) return output.toString(Charsets.UTF_8.name())
                        if (output.size() + count > MAX_SUGGESTION_BYTES) return null
                        output.write(buffer, 0, count)
                    }
                }
                return null
            } catch (_: IOException) {
                return null
            } finally {
                connection.disconnect()
            }
        }
    }

    private const val MAX_SUGGESTION_BYTES = 32 * 1024
}
