package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.R
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Attach
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Pause
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway
import io.github.mymayankyadav.lemma.browser.session.ApprovalStore
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.rules.Origin
import org.mozilla.geckoview.WebExtension
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Uses the existing supervised authorization and command lease for the selected Personal page. */
internal class MiniWatchConnection(
    private val activity: Activity,
    private val ownerPresent: () -> Boolean,
    private val address: () -> String?,
    private val bind: (Binding) -> Any,
    private val resumeKit: () -> Boolean,
    private val pauseKit: () -> Unit,
    private val detachKit: () -> Unit,
) : BrowserSessionHost.Surface, AutoCloseable {
    data class Binding(val extension: WebExtension, val audit: (Any) -> Unit, val policy: (Origin, String) -> Boolean)
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var tabId: String? = null
    private var session: Any? = null
    private var attachment: Attach? = null
    private var canResume = false
    private var status = R.string.mini_watch_ready
    private var companion: WatchPanel? = null
    private var closed = false
    private val gateway = InstalledBrowserGateway(activity, address, ::mount, ::detach, pauseKit)
    private val browser = BrowserSessionHost(gateway, this, object : BrowserSessionHost.Kit {
        override fun execute(work: Work) = this@MiniWatchConnection.execute(work)
        override fun pause() = pauseKit()
        override fun end() = detach()
    }, ApprovalStore(Clock.systemUTC()), Clock.systemUTC(), ui::post, { delay, action ->
        ui.postDelayed(action, delay)
        AutoCloseable { ui.removeCallbacks(action) }
    })

    init { gateway.bindSiteAccessOwner(::visibleAndUnlocked) }

    fun start(id: String?): Boolean {
        if (id == null || !visibleAndUnlocked() || !gateway.hasStartPage()) return false
        if (tabId != null && tabId != id) end()
        if (canResume) return resume()
        tabId = id
        browser.start(Setup(Mode.WATCH, null, null, activity.getString(R.string.mini_watch_task), "research", false))
        return true
    }

    fun resume(): Boolean {
        if (!visibleAndUnlocked()) return false
        if (canResume) {
            browser.resume()
            return true
        }
        return resumeKit()
    }

    fun pause(locked: Boolean = false) {
        if (tabId == null) return
        pauseKit()
        browser.pause(if (locked) Pause.LOCKED else Pause.BACKGROUND)
    }

    fun tabChanged(selected: String?) {
        if (tabId != null && tabId != selected) end()
    }

    fun end() {
        if (tabId == null) return
        tabId = null
        browser.pause(Pause.EXPIRED)
        setStatus(R.string.mini_watch_ready)
    }

    override fun close() {
        if (closed) return
        closed = true
        browser.close()
        gateway.close()
        companion = null
    }

    override fun visibleAndUnlocked() = !closed && ownerPresent()
    override fun prepare(selection: Setup) = setStatus(R.string.mini_watch_starting)
    override fun active(mode: Mode) = setStatus(R.string.mini_watch_live)
    override fun keepScreenOn(on: Boolean) = Unit // Watch follows the owner's normal screen timeout.
    override fun attach(line: Attach?) { attachment = line; companion?.refresh() }
    override fun attachApproval(approved: Boolean) = Unit
    override fun paused(reason: Pause) {
        canResume = reason != Pause.EXPIRED
        setStatus(if (canResume) R.string.mini_watch_paused else R.string.mini_watch_ready)
    }
    override fun idle() = setStatus(R.string.mini_watch_ready)
    override fun unavailable(canResume: Boolean) {
        this.canResume = canResume
        setStatus(R.string.mini_watch_unavailable)
    }

    private fun mount(prepared: InstalledBrowserGateway.BrowserBinding, current: () -> Boolean): CompletableFuture<Unit> {
        val result = CompletableFuture<Unit>()
        val id = tabId
        ui.post {
            if (prepared.permit.mode() != Mode.WATCH || id == null || id != tabId || !visibleAndUnlocked() || !current()) {
                result.completeExceptionally(IllegalStateException("Watch requires the selected Personal page"))
                return@post
            }
            try {
                B39.installWatch(InstalledDriveRuntime.personalRuntime(activity), prepared.policy.networkAudit).accept({ extension ->
                    try {
                        check(extension != null && id == tabId && visibleAndUnlocked() && current())
                        session = bind(Binding(extension, { event ->
                            prepared.policy.recordWatch((B39.call(event, "getPhase") as Enum<*>).name,
                                B39.call(event, "getCount") as Int, B39.call(event, "getApplied") == true)
                        }, { origin, action ->
                            action == "READ" && current() && prepared.policy.permitsRead(origin)
                        }))
                        check(resumeKit()) { "The selected Personal page is no longer visible" }
                        canResume = false
                        result.complete(Unit)
                    } catch (failure: Exception) {
                        detach()
                        result.completeExceptionally(failure)
                    }
                }, { error -> result.completeExceptionally(error ?: IllegalStateException("Watch is unavailable")) })
            } catch (failure: Exception) {
                result.completeExceptionally(failure)
            }
        }
        return result
    }

    private fun detach() {
        session = null
        detachKit()
    }

    private fun execute(work: Work): CompletableFuture<Outcome> {
        val current = session ?: return CompletableFuture.completedFuture(Outcome.refused("owner_required"))
        if (work.permit().mode() != Mode.WATCH || !work.active().asBoolean || !visibleAndUnlocked()) {
            return CompletableFuture.completedFuture(Outcome.refused("owner_required"))
        }
        if (work.command().kind() !in setOf(Kind.NEXT, Kind.SNAPSHOT) || work.claim().args().length() != 0) {
            return CompletableFuture.completedFuture(Outcome.refused("unsupported"))
        }
        return B39.readWatch(current).thenApply { read ->
            if (session !== current || !work.active().asBoolean || !visibleAndUnlocked()) Outcome.refused("owner_required")
            else Outcome.done(watchDocument(work, read))
        }
    }

    /** Project only B39's audited and redacted Watch item names into the established Core response. */
    private fun watchDocument(work: Work, snapshot: JSONObject): JSONObject {
        val items = snapshot.getJSONArray("items")
        val summary = (0 until minOf(items.length(), 20)).asSequence().mapNotNull { index ->
            (items.optJSONObject(index)?.opt("name") as? String)?.filterNot(Char::isISOControl)?.trim()?.takeIf(String::isNotEmpty)
        }.joinToString(" · ").take(160)
        return JSONObject().put("kind", "snapshot").put("document", JSONObject()
            .put("session_id", work.command().session().toString()).put("snapshot_ref", UUID.randomUUID().toString())
            .put("summary", summary.ifBlank { activity.getString(R.string.mini_watch_no_items) }).put("targets", JSONArray()))
    }

    private fun setStatus(resource: Int) { status = resource; companion?.refresh() }

    fun companion(selectedId: String, dismiss: () -> Unit): View = WatchPanel(selectedId, dismiss).also { companion = it }

    private inner class WatchPanel(private val selectedId: String, dismiss: () -> Unit) : LinearLayout(activity) {
        private val statusText = TextView(activity).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        private val start = button(R.string.mini_watch_start) { this@MiniWatchConnection.start(selectedId) }
        private val copy = button(R.string.mini_watch_copy) {
            val line = attachment ?: return@button
            if (browser.mayShare(line)) activity.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.mini_watch_attach), line.line()))
        }
        private val handOff = button(R.string.mini_watch_open_claude) {
            val line = attachment ?: return@button
            if (browser.mayShare(line)) runCatching {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(line.claudeLink().toASCIIString())))
            }
        }
        init {
            orientation = VERTICAL
            addView(statusText)
            addView(start)
            addView(copy)
            addView(handOff)
            addView(button(android.R.string.cancel, dismiss))
            refresh()
        }
        fun refresh() {
            statusText.setText(status)
            start.setText(if (canResume) R.string.mini_watch_resume else R.string.mini_watch_start)
            start.visibility = if (status == R.string.mini_watch_live || status == R.string.mini_watch_starting) GONE else VISIBLE
            copy.visibility = if (attachment != null) VISIBLE else GONE
            handOff.visibility = copy.visibility
        }
        override fun onDetachedFromWindow() {
            if (companion === this) companion = null
            super.onDetachedFromWindow()
        }
        private fun button(label: Int, action: () -> Unit) = Button(activity).apply {
            setText(label)
            minimumHeight = (48 * resources.displayMetrics.density).toInt()
            isAllCaps = false
            setOnClickListener { action() }
        }
    }
}
