package io.github.mymayankyadav.lemma.browser

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.mini.PersonalBrowserSession
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.history.HistoryStore
import java.util.UUID
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier
import java.util.function.Consumer

/** Canary's native Lemma bar operations. All bridge replies are delivered on the UI thread. */
object BrowserSearch {
    private const val LOCAL_MS = 50
    private const val SUGGEST_MS = 300
    private const val MAX_SUGGESTIONS = 10
    private const val HOST_REQUEST = "io.github.mymayankyadav.lemma.browser.HOST_REQUEST"
    private const val HOST_REQUEST_TIMEOUT_MS = 10_000L
    private val main = Handler(Looper.getMainLooper())
    private val local = workers("lemma-local-search")
    private val web = workers("lemma-search-suggestions")
    private val pending = mutableMapOf<String, ForegroundRequest>()

    @JvmStatic
    fun isAvailable(context: Context): Boolean = NativeSearchPolicy.mayReadPersonalSources(BrowserEntry.isAvailable(context)) {
        InstalledDriveRuntime.isPersonalProcess(context)
    }

    @JvmStatic
    fun isAvailable(context: Context, method: String): Boolean = isAvailable(context) && when (method) {
        "browserSearchLocal", "browserSuggest", "browserOpenTab" -> true
        "browserSettingsOpen" -> A23BrowserKitAdapter.hasSettings
        else -> false
    }

    @JvmStatic
    fun searchLocal(context: Context, q: String, limit: Int, current: BooleanSupplier, reply: Consumer<JSONObject>) {
        val budget = BrowserSearchBudget(SystemClock::elapsedRealtime, LOCAL_MS)
        onMain {
            if (!mayStart(context, "browserSearchLocal", current, reply)) return@onMain
            if (q.length > 512 || limit !in 1..50) {
                reply.accept(outcome("invalid_request"))
                return@onMain
            }
            val query = q.trim()
            if (query.isEmpty()) {
                reply.accept(localResults(emptyList()))
                return@onMain
            }
            val app = context.applicationContext
            val activeTabs = BrowserActivity.personalShell()?.personalSearchTabs()
                ?: PersonalBrowserSession.activeRegistry()?.personalSearchTabs()
            val liveTabs = matchingTabs(activeTabs.orEmpty(), query, limit)
            var tabs = liveTabs
            val response = TimedReply(budget, current, reply) { localResults(tabs) }
            if (tabs.size == limit) {
                response.complete(localResults(tabs))
                return@onMain
            }
            execute(local, response) {
                val openTabs = if (activeTabs != null) liveTabs else {
                    val stored = runCatching { ManualTabView.storedPersonalSearchTabs(app) }.getOrDefault(emptyList())
                    matchingTabs(stored, query, limit).also { rows -> main.post { tabs = rows } }
                }
                val remaining = limit - openTabs.size
                if (remaining == 0) {
                    main.post { response.complete(localResults(openTabs)) }
                } else if (budget.canWork()) {
                    HistoryStore.personal(app).searchPersonal(query, remaining, budget::canWork) { result ->
                        val matches = result.getOrDefault(emptyList()).map { row ->
                            Row(if (row.bookmarked) "bookmark" else "history", row.address, row.title)
                        }
                        response.complete(localResults(openTabs + matches))
                    }
                }
            }
        }
    }

    @JvmStatic
    fun suggest(context: Context, q: String, current: BooleanSupplier, reply: Consumer<JSONObject>) {
        val budget = BrowserSearchBudget(SystemClock::elapsedRealtime, SUGGEST_MS)
        onMain {
            if (!mayStart(context, "browserSuggest", current, reply)) return@onMain
            if (q.length > 512) {
                reply.accept(outcome("invalid_request"))
                return@onMain
            }
            val app = context.applicationContext
            val query = q.trim()
            val response = TimedReply(budget, current, reply) { suggestions(emptyList()) }
            if (!NativeSearchPolicy.maySuggest(true, true, query)) {
                response.complete(suggestions(emptyList()))
                return@onMain
            }
            execute(web, response) {
                A23BrowserKitAdapter.engineSuggestions(app, query, MAX_SUGGESTIONS, budget) { result ->
                    main.post {
                        val rows = if (A23BrowserKitAdapter.suggestionsEnabled(app)) result.getOrDefault(emptyList()) else emptyList()
                        response.complete(suggestions(rows))
                    }
                }
            }
        }
    }

    @JvmStatic
    fun openSettings(context: Context, current: BooleanSupplier, reply: Consumer<JSONObject>) = onMain {
        if (mayStart(context, "browserSettingsOpen", current, reply)) {
            stage(context, current, { reply.accept(outcome(it)) }, A23BrowserKitAdapter::openSettings)
        }
    }

    @JvmStatic
    fun openTab(context: Context, url: String, background: Boolean, current: BooleanSupplier, reply: Consumer<JSONObject>) = onMain {
        if (!mayStart(context, "browserOpenTab", current, reply)) return@onMain
        val address = BrowserIntent.webAddress(url)
        if (address == null) {
            reply.accept(outcome("invalid_request"))
        } else if (background) {
            val result = runCatching {
                BrowserActivity.personalShell()?.openHostTab(address, background = true)
                    ?: PersonalBrowserSession.activeRegistry()?.openHostTab(address, background = true)
                    ?: ManualTabView.storeBackgroundPersonalTab(context.applicationContext, address)
            }.getOrDefault(false)
            reply.accept(outcome(if (result) null else "unavailable"))
        } else {
            stage(context, current, { reply.accept(outcome(it)) }) { shell -> shell.openHostTab(address, background = false) }
        }
    }

    @JvmStatic
    fun openAskHandoff(
        context: Context, text: String?, sanitizedJpeg: ByteArray?, current: BooleanSupplier, delivered: Consumer<Boolean>,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper() || !isAvailable(context) || !A23BrowserKitAdapter.hasCompanion
            || !current.asBoolean || (text.isNullOrBlank() && sanitizedJpeg == null) || (text != null && text.length > 8_000)
            || (sanitizedJpeg != null && sanitizedJpeg.size !in 1..1_000_000)) {
            delivered.accept(false)
            return
        }
        val jpeg = sanitizedJpeg?.copyOf()
        stage(context, current, { failure -> delivered.accept(failure == null) }) { shell ->
            A23BrowserKitAdapter.openCompanion(shell, text, jpeg)
        }
    }

    private data class ForegroundRequest(
        val current: BooleanSupplier, val reply: (String?) -> Unit, val open: (ManualTabView) -> Boolean,
    )

    private fun stage(
        context: Context, current: BooleanSupplier, reply: (String?) -> Unit, open: (ManualTabView) -> Boolean,
    ): Boolean {
        if (pending.size >= 8) {
            reply("unavailable")
            return false
        }
        val id = UUID.randomUUID().toString()
        pending[id] = ForegroundRequest(current, reply, open)
        // Only the one-use identifier crosses the exported Activity boundary or enters its launch Intent.
        val intent = Intent(context, BrowserActivity::class.java).setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(HOST_REQUEST, id)
        try {
            context.startActivity(intent)
        } catch (_: RuntimeException) {
            abandon(id)
            return false
        }
        main.postDelayed({ abandon(id) }, HOST_REQUEST_TIMEOUT_MS)
        return true
    }

    internal fun requestId(intent: Intent?): String? {
        if (intent == null || intent.action != Intent.ACTION_MAIN || intent.data != null) return null
        val id = runCatching { intent.getStringExtra(HOST_REQUEST) }.getOrNull() ?: return null
        return id.takeIf(pending::containsKey)
    }

    internal fun deliver(id: String, shell: ManualTabView) {
        val request = pending.remove(id) ?: return
        val error = when {
            !request.current.asBoolean -> "state_changed"
            runCatching { request.open(shell) }.getOrDefault(false) -> null
            else -> "unavailable"
        }
        request.reply(error)
    }

    internal fun abandon(id: String) {
        val request = pending.remove(id) ?: return
        request.reply(if (request.current.asBoolean) "unavailable" else "state_changed")
    }

    private fun mayStart(context: Context, method: String, current: BooleanSupplier, reply: Consumer<JSONObject>): Boolean {
        val error = when {
            !isAvailable(context, method) -> "unsupported"
            !current.asBoolean -> "state_changed"
            else -> return true
        }
        reply.accept(outcome(error))
        return false
    }

    private fun execute(executor: ThreadPoolExecutor, response: TimedReply, work: () -> Unit) {
        if (!response.budget.canWork()) {
            response.complete()
            return
        }
        try {
            response.task = executor.submit(Runnable {
                if (response.budget.canWork()) {
                    try { work() } catch (_: RuntimeException) { main.post { response.complete() } }
                }
            })
        } catch (_: RejectedExecutionException) {
            response.complete()
        }
    }

    private class TimedReply(
        val budget: BrowserSearchBudget, private val current: BooleanSupplier, private val reply: Consumer<JSONObject>,
        private val fallback: () -> JSONObject,
    ) {
        private val expire = Runnable { complete() }
        var task: Future<*>? = null

        init { main.postDelayed(expire, budget.remainingMillis().toLong()) }

        fun complete(result: JSONObject? = null) {
            if (!budget.finish()) return
            main.removeCallbacks(expire)
            task?.cancel(true)
            reply.accept(when {
                !current.asBoolean -> outcome("state_changed")
                result == null || budget.remainingMillis() == 0 -> fallback()
                else -> result
            })
        }
    }

    private data class Row(val kind: String, val url: String, val title: String)

    private fun matchingTabs(tabs: List<ManualTabView.PersonalSearchTab>, query: String, limit: Int): List<Row> = tabs.asSequence()
        .filter { it.address.contains(query, ignoreCase = true) || it.title.contains(query, ignoreCase = true) }
        .distinctBy { it.address }
        .take(limit)
        .map { Row("tab", it.address, it.title.ifBlank { it.address }) }
        .toList()

    private fun localResults(rows: List<Row>): JSONObject = outcome(null).put("results", JSONArray().apply {
        rows.forEach { put(JSONObject().put("kind", it.kind).put("url", it.url).put("title", it.title)) }
    })

    private fun suggestions(rows: List<String>): JSONObject = outcome(null).put("suggestions", JSONArray(rows))

    private fun outcome(error: String?): JSONObject = JSONObject().put("ok", error == null).apply {
        if (error != null) put("error", error)
    }

    private fun onMain(work: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) work() else main.post { work() }
    }

    private fun workers(name: String) = ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, name).apply { isDaemon = true }
    }
}
