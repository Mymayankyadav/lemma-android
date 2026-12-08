package io.github.mymayankyadav.lemma.browser

import android.content.Context
import org.json.JSONArray
import org.lemma.browser.shell.ManualTabView
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** B28/B34 contracts used by the host while its Kit pin is on main. */
internal object A23BrowserKitAdapter {
    // B28 PR #25 at 40b0c5a. Drop these declarations for its imports when the Kit pin moves.
    private enum class SuggestionScope { ALL, CLIPBOARD, TABS, BOOKMARKS, HISTORY, LEMMA, MONEY, WEB, ANSWERS, ASK, COMMANDS }

    private interface SuggestionProvider {
        val id: String
        val scope: SuggestionScope
        suspend fun suggest(query: String, limit: Int): List<Suggestion>
    }

    private data class Suggestion(
        val id: String, val title: String, val action: SuggestionAction, val subtitle: String? = null,
        val score: Double = 0.0, val updatedAtMillis: Long? = null,
    )

    private sealed interface SuggestionAction {
        data class Navigate(val address: String) : SuggestionAction
        data class SwitchTab(val tabId: String, val address: String) : SuggestionAction
        data class Search(val query: String) : SuggestionAction
        data class Ask(val question: String) : SuggestionAction
        data object SearchImage : SuggestionAction
        data class Host(val open: () -> Unit) : SuggestionAction
    }

    // The B34 entry only opens a Hand-off draft. Its own Send control owns transport.
    private fun interface CompanionHandoff {
        fun open(text: String?, jpeg: ByteArray?): Boolean
    }

    private val companion by lazy { shellMethod("openCompanionHandoff", String::class.java, ByteArray::class.java) }
    // B32 publishes this native host entry point for A23.
    private val settings by lazy { shellMethod("showBrowserSettings") }

    val hasCompanion: Boolean get() = companion != null
    val hasSettings: Boolean get() = settings != null

    fun openCompanion(shell: ManualTabView, text: String?, jpeg: ByteArray?): Boolean {
        val entry = companion ?: return false
        val handoff = CompanionHandoff { draftText, draftImage ->
            entry.invoke(shell, draftText, draftImage) == true
        }
        return handoff.open(text, jpeg)
    }

    fun openSettings(shell: ManualTabView): Boolean {
        val entry = settings ?: return false
        entry.invoke(shell)
        return true
    }

    private fun shellMethod(name: String, vararg types: Class<*>) = try {
        ManualTabView::class.java.getMethod(name, *types)
    } catch (_: NoSuchMethodException) {
        null
    }

    // These storage names and migrations are the B32 BrowserPreferences contract.
    private const val PREFERENCES = "browser_preferences"
    private const val PREFIX = "browser.preference."
    private const val CHROME_PREFERENCES = "lemma.browser.chrome"

    fun suggestionsEnabled(context: Context): Boolean {
        val values = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).all
        val stored = values[PREFIX + "searchSuggestions"] ?: values["searchSuggestions"] ?: values["suggestionsEnabled"]
        val chrome = context.getSharedPreferences(CHROME_PREFERENCES, Context.MODE_PRIVATE).all["search_suggestions"]
        return NativeSearchPolicy.suggestionsEnabled(stored, chrome)
    }

    fun engineSuggestions(
        context: Context, query: String, limit: Int, budget: BrowserSearchBudget, reply: (Result<List<String>>) -> Unit,
    ) {
        val values = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).all
        val chrome = context.getSharedPreferences(CHROME_PREFERENCES, Context.MODE_PRIVATE).all
        val stored = (values[PREFIX + "searchEngine"] ?: values["searchEngine"] ?: chrome["search_engine"]) as? String
        val engine = stored?.trim()?.uppercase(Locale.ROOT) ?: "GOOGLE"
        val provider = EngineSuggestions(engine, budget) { suggestionsEnabled(context) }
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
