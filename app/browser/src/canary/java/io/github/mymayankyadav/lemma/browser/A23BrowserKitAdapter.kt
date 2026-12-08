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
    private enum class Scope { SEARCH_ENGINE }

    private interface SuggestionProvider {
        val id: String
        val scope: Scope
        suspend fun suggest(query: String, limit: Int): List<String>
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

    fun suggestionsEnabled(context: Context): Boolean {
        val values = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).all
        val stored = values[PREFIX + "searchSuggestions"] ?: values["searchSuggestions"] ?: values["suggestionsEnabled"]
        return NativeSearchPolicy.suggestionsEnabled(stored)
    }

    fun engineSuggestions(
        context: Context, query: String, limit: Int, budget: BrowserSearchBudget, reply: (Result<List<String>>) -> Unit,
    ) {
        val values = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).all
        val stored = (values[PREFIX + "searchEngine"] ?: values["searchEngine"]) as? String
        val engine = stored?.trim()?.uppercase(Locale.ROOT) ?: "GOOGLE"
        val provider = EngineSuggestions(engine, budget) { suggestionsEnabled(context) }
        suspend { provider.suggest(query, limit) }.startCoroutine(object : Continuation<List<String>> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<List<String>>) = reply(result)
        })
    }

    private class EngineSuggestions(
        override val id: String, private val budget: BrowserSearchBudget, private val enabled: () -> Boolean,
    ) : SuggestionProvider {
        override val scope = Scope.SEARCH_ENGINE

        override suspend fun suggest(query: String, limit: Int): List<String> {
            val address = NativeSearchPolicy.suggestionUri(true, enabled(), id, query) ?: return emptyList()
            if (!mayFetch()) return emptyList()
            val body = request(address) ?: return emptyList()
            if (!mayFetch()) return emptyList()
            val results = JSONArray(body).optJSONArray(1) ?: return emptyList()
            return (0 until results.length()).asSequence()
                .mapNotNull { results.opt(it) as? String }
                .map { it.trim() }
                .filter { it.length in 1..512 && it.none(Char::isISOControl) }
                .distinct().take(limit).toList()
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
