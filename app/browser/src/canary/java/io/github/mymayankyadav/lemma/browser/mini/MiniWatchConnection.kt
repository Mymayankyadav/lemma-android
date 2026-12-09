package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.R
import io.github.mymayankyadav.lemma.browser.session.ApprovalStore
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Attach
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Pause
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway.PendingRequest
import io.github.mymayankyadav.lemma.browser.session.NotificationRequestDelivery
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Recipient
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.rules.Origin
import org.lemma.browser.shell.PersonalCompanionDraft
import org.mozilla.geckoview.WebExtension
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Uses the existing supervised authorization and command lease for the selected Personal page. */
internal class MiniWatchConnection(
    private val activity: Activity,
    private val workspacePresent: () -> Boolean,
    private val ownerViewingPage: () -> Boolean,
    address: () -> String?,
    private val bind: (Binding) -> Any,
    private val resumeKit: () -> Boolean,
    private val pauseKit: () -> Unit,
    private val detachKit: () -> Unit,
    gatewayOverride: WatchGateway? = null,
) : BrowserSessionHost.Surface, AutoCloseable {
    data class Binding(val extension: WebExtension, val audit: (Any) -> Unit, val policy: (Origin, String) -> Boolean)

    interface WatchGateway : BrowserSessionHost.Gateway, AutoCloseable {
        fun hasStartPage(): Boolean
        fun pendingRequest(id: UUID): CompletableFuture<PendingRequest?>
    }

    private class InstalledWatchGateway(private val installed: InstalledBrowserGateway) : WatchGateway,
        BrowserSessionHost.Gateway by installed {
        override fun hasStartPage() = installed.hasStartPage()
        override fun pendingRequest(id: UUID) = installed.pendingRequest(id)
        override fun close() = installed.close()
    }

    private data class Routing(val session: UUID, val until: Instant)
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var tabId: String? = null
    @Volatile private var routing: Routing? = null
    private var session: Any? = null
    private var permit: Permit? = null
    private var attachment: Attach? = null
    private var serverPaused = false
    private var wantsRead = false
    private var reading = false
    private var status = R.string.mini_watch_ready
    private var companion: WatchPanel? = null
    private var reviewed: PendingRequest? = null
    private var review: AlertDialog? = null
    private var closed = false
    private val gateway = gatewayOverride ?: InstalledWatchGateway(
        InstalledBrowserGateway(activity, address, ::mount, ::detach, ::pausePage),
    )
    private val browser = BrowserSessionHost(object : BrowserSessionHost.Gateway by gateway {
        override fun connect(permit: Permit, kit: Recipient) = gateway.connect(permit, kit).also {
            this@MiniWatchConnection.permit = permit
        }
    }, this, object : BrowserSessionHost.Kit {
        override fun execute(work: Work) = this@MiniWatchConnection.execute(work)
        override fun pause() = pausePage()
        override fun end() = detach()
    }, ApprovalStore(Clock.systemUTC()), Clock.systemUTC(), ui::post, { delay, action ->
        ui.postDelayed(action, delay)
        AutoCloseable { ui.removeCallbacks(action) }
    })
    private val delivery = NotificationRequestDelivery(gateway::pendingRequest,
        { !closed && workspacePresent() && activity.hasWindowFocus() },
        { request, _ -> deliver(request) }, ui::post)

    init { gateway.bindSiteAccessOwner(::visibleAndUnlocked) }

    fun start(id: String?): Boolean {
        if (id == null || !ownerViewingPage() || review != null || !gateway.hasStartPage()) return false
        if (tabId != null && tabId != id) end()
        if (serverPaused || session != null) return resume()
        tabId = id
        wantsRead = true
        browser.start(Setup(Mode.WATCH, null, null, activity.getString(R.string.mini_watch_task), "research", false))
        return true
    }

    fun resume(): Boolean {
        if (!ownerViewingPage() || review != null || tabId == null) return false
        if (serverPaused) {
            wantsRead = true
            browser.resume()
            return true
        }
        if (session == null || !resumeKit()) return false
        wantsRead = true
        reading = true
        setStatus(R.string.mini_watch_live)
        return true
    }

    /** Input withdraws page authority while leaving the owner-visible chat controls in place. */
    fun ownerInput() {
        pausePage()
        if (status == R.string.mini_watch_live) setStatus(R.string.mini_watch_paused)
    }

    fun ownerFocusChanged(focused: Boolean) {
        if (focused) delivery.visibilityChanged()
        else if (review != null) ownerInput()
        else pause()
    }

    fun visibilityChanged() { delivery.visibilityChanged() }

    fun pause(locked: Boolean = false) {
        if (locked || !workspacePresent()) companion?.dismissDraft()
        if (tabId == null) return
        dismissReview()
        pausePage()
        browser.pause(if (locked) Pause.LOCKED else Pause.BACKGROUND)
    }

    fun requestAttachment(id: UUID) {
        if (routing != null && !closed) delivery.request(id)
    }

    fun ownsSession(id: UUID?) = routing?.let { it.session == id && Instant.now().isBefore(it.until) } == true

    fun tabChanged(selected: String?) {
        pageChanged()
        if (tabId != null && tabId != selected) end()
    }

    fun pageChanged() { companion?.pageChanged() }

    fun end() {
        if (tabId == null) return
        dismissReview()
        delivery.request(null)
        tabId = null
        routing = null
        permit = null
        reviewed = null
        browser.pause(Pause.EXPIRED)
        setStatus(R.string.mini_watch_ready)
    }

    private fun canStop(id: String) = tabId == id &&
        (session != null || serverPaused || status == R.string.mini_watch_starting)

    private fun stopFromOwner(id: String) {
        if (closed || !canStop(id) || !ownerViewingPage() || review != null) return
        tabId = null
        serverPaused = false
        browser.stop()
    }

    override fun close() {
        if (closed) return
        closed = true
        routing = null
        companion?.dismissDraft()
        dismissReview()
        delivery.close()
        browser.close()
        gateway.close()
        companion = null
    }

    override fun visibleAndUnlocked() = !closed &&
        (ownerViewingPage() || (workspacePresent() && review?.window?.decorView?.hasWindowFocus() == true))

    override fun prepare(selection: Setup) = setStatus(R.string.mini_watch_starting)
    override fun active(mode: Mode) {
        serverPaused = false
        setStatus(if (reading) R.string.mini_watch_live else R.string.mini_watch_paused)
    }
    override fun keepScreenOn(on: Boolean) = Unit // Watch follows the owner's normal screen timeout.
    override fun attach(line: Attach?) {
        attachment = line
        if (line != null) permit?.let { routing = Routing(it.session(), line.expires()) }
        companion?.refresh()
    }

    override fun attachApproval(approved: Boolean) {
        reviewed = null
        dismissReview()
        report(if (approved) R.string.mini_watch_chat_approved else R.string.mini_watch_request_unavailable)
    }

    override fun paused(reason: Pause) {
        dismissReview()
        serverPaused = reason != Pause.EXPIRED
        if (!serverPaused) clearSession()
        setStatus(if (serverPaused) R.string.mini_watch_paused else R.string.mini_watch_ready)
    }
    override fun idle() { clearSession(); setStatus(R.string.mini_watch_ready) }
    override fun unavailable(canResume: Boolean) {
        serverPaused = canResume
        if (!canResume) clearSession()
        setStatus(R.string.mini_watch_unavailable)
    }

    private fun clearSession() {
        routing = null
        permit = null
        reviewed = null
        delivery.request(null)
        if (session != null) detach()
    }

    private fun deliver(pending: PendingRequest?) {
        if (pending == null || !pending.current() || !ownsSession(pending.access.session())) {
            report(R.string.mini_watch_request_unavailable)
            return
        }
        val before = reviewed
        reviewed = pending
        if (!browser.requestAttach(pending.access)) {
            reviewed = before
            report(R.string.mini_watch_request_unavailable)
        } else if (!browser.mayApproveAttach(pending.access)) {
            report(R.string.mini_watch_review_after_resume)
        }
    }

    override fun reviewAttach(request: AccessRequest) {
        val pending = reviewed ?: return
        if (pending.access != request || !pending.current() || !ownerViewingPage() || !browser.mayApproveAttach(request)) return
        dismissReview()
        ownerInput()
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.mini_watch_allow_chat)
            .setMessage(request.label())
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mini_watch_allow, null)
            .create()
        review = dialog
        dialog.setOnDismissListener { if (review === dialog) review = null }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
            if (review !== dialog || reviewed !== pending || !pending.current() || !browser.mayApproveAttach(request)) {
                dismissReview()
                report(R.string.mini_watch_request_unavailable)
                return@setOnClickListener
            }
            button.isEnabled = false
            // Retain this owner-focused dialog until the grant is committed and checked against the lease.
            browser.approveAttach(request)
        }
    }

    private fun dismissReview() {
        val previous = review
        review = null
        previous?.dismiss()
    }

    private fun report(message: Int) {
        if (!closed && workspacePresent()) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun mayMountWatch(id: String, current: () -> Boolean) =
        !closed && tabId == id && ownerViewingPage() && review == null && current()

    private fun mount(prepared: InstalledBrowserGateway.BrowserBinding, current: () -> Boolean): CompletableFuture<Unit> {
        val result = CompletableFuture<Unit>()
        val id = tabId
        ui.post {
            if (prepared.permit.mode() != Mode.WATCH || id == null || !mayMountWatch(id, current)) {
                result.completeExceptionally(IllegalStateException("Watch requires the selected Personal page"))
                return@post
            }
            try {
                B39.installWatch(InstalledDriveRuntime.personalRuntime(activity), prepared.policy.networkAudit).accept({ extension ->
                    try {
                        val installed = checkNotNull(extension) { "Watch extension is unavailable" }
                        mountAuthorizedWatch(id, current, Binding(installed, { event ->
                            prepared.policy.recordWatch((B39.call(event, "getPhase") as Enum<*>).name,
                                B39.call(event, "getCount") as Int, B39.call(event, "getApplied") == true)
                        }, { origin, action -> action == "READ" && current() && prepared.policy.permitsRead(origin) }))
                        result.complete(Unit)
                    } catch (failure: Exception) {
                        result.completeExceptionally(failure)
                    }
                }, { error -> result.completeExceptionally(error ?: IllegalStateException("Watch is unavailable")) })
            } catch (failure: Exception) {
                result.completeExceptionally(failure)
            }
        }
        return result
    }

    internal fun mountAuthorizedWatch(id: String, current: () -> Boolean, binding: Binding) {
        // An obsolete installation can finish after a new Watch is already attached.
        check(mayMountWatch(id, current))
        try {
            session = bind(binding)
            reading = wantsRead && resumeKit()
        } catch (failure: Exception) {
            detach()
            throw failure
        }
    }

    private fun pausePage() {
        wantsRead = false
        reading = false
        pauseKit()
    }

    private fun detach() {
        session = null
        wantsRead = false
        reading = false
        detachKit()
    }

    private fun execute(work: Work): CompletableFuture<Outcome> {
        val current = session ?: return CompletableFuture.completedFuture(Outcome.refused("owner_required"))
        fun owned() = reading && session === current && work.active().asBoolean && ownerViewingPage() && review == null
        if (work.permit().mode() != Mode.WATCH || !owned()) return CompletableFuture.completedFuture(Outcome.refused("owner_required"))
        if (work.command().kind() !in setOf(Kind.NEXT, Kind.SNAPSHOT) || work.claim().args().length() != 0) {
            return CompletableFuture.completedFuture(Outcome.refused("unsupported"))
        }
        return B39.readWatch(current).handle { read, failure ->
            when {
                !owned() -> Outcome.refused("owner_required")
                failure != null -> Outcome.refused("offline")
                else -> Outcome.done(watchDocument(work, read))
            }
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

    fun companion(selectedId: String, currentAddress: () -> String?, dismiss: () -> Unit): View =
        WatchPanel(selectedId, currentAddress, dismiss).also { companion = it }

    private fun openClaude(url: URI, error: Int): Boolean {
        val link = Intent(Intent.ACTION_VIEW, Uri.parse(url.toASCIIString())).addCategory(Intent.CATEGORY_BROWSABLE)
        return runCatching {
            activity.startActivity(Intent.createChooser(link, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(ComponentName(activity, BrowserActivity::class.java))))
        }.onFailure { report(error) }.isSuccess
    }

    private inner class WatchPanel(
        private val selectedId: String,
        private val currentAddress: () -> String?,
        dismiss: () -> Unit,
    ) : ScrollView(activity), AutoCloseable {
        private var draftDialog: AlertDialog? = null
        private var draftAddress: String? = null
        private val statusText = TextView(activity).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val start = button(R.string.mini_watch_start) { this@MiniWatchConnection.start(selectedId) }
        private val stop = button(R.string.mini_watch_stop_button) {
            if (isShown && companion === this) stopFromOwner(selectedId)
        }.apply {
            contentDescription = activity.getString(R.string.mini_watch_stop)
        }
        private val copy = button(R.string.mini_watch_copy) {
            val line = attachment ?: return@button
            if (!ownerViewingPage() || !browser.mayShare(line)) return@button
            val clip = ClipData.newPlainText(activity.getString(R.string.mini_watch_attach), line.line())
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        }
        private val handOff = button(R.string.mini_watch_open_claude) {
            val line = attachment ?: return@button
            if (!ownerViewingPage() || !browser.mayShare(line)) return@button
            openClaude(line.claudeLink(), R.string.mini_watch_open_unavailable)
        }
        private val shareActions = LinearLayout(activity).apply {
            addView(copy, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(handOff, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        init {
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(statusText, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    addView(start)
                    addView(stop)
                    addView(button(android.R.string.cancel, dismiss).apply {
                        text = "×"
                        contentDescription = activity.getString(R.string.mini_watch_close_panel)
                    })
                })
                addView(shareActions)
                addView(button(R.string.mini_companion_draft, ::showDraft))
            })
            refresh()
        }

        private fun showDraft() {
            if (draftDialog != null || !isShown || !ownerViewingPage()) return
            val address = currentAddress() ?: return
            val link = PersonalCompanionDraft.pageLink(address)
            val question = EditText(activity).apply {
                setHint(R.string.mini_companion_question)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                filters = arrayOf(InputFilter.LengthFilter(2_000))
                minLines = 2
                maxLines = 5
            }
            val includePage = CheckBox(activity).apply {
                setText(R.string.mini_companion_include_link)
                visibility = if (link == null) GONE else VISIBLE
                minHeight = (48 * resources.displayMetrics.density).toInt()
            }
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val padding = (24 * resources.displayMetrics.density).toInt()
                setPadding(padding, 0, padding, 0)
                addView(question)
                if (link != null) {
                    addView(includePage)
                    addView(TextView(activity).apply { text = link.toASCIIString() })
                }
            }
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.mini_companion_draft)
                .setView(content)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mini_companion_open_draft, null)
                .create()
            draftDialog = dialog
            draftAddress = address
            dialog.setOnDismissListener {
                if (draftDialog === dialog) {
                    draftDialog = null
                    draftAddress = null
                }
            }
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (draftDialog !== dialog || !isShown || !workspacePresent() || currentAddress() != address ||
                    dialog.window?.decorView?.hasWindowFocus() != true) {
                    dismissDraft()
                    return@setOnClickListener
                }
                val target = PersonalCompanionDraft.claude(question.text.toString(), link.takeIf { includePage.isChecked })
                if (target == null) {
                    question.error = activity.getString(R.string.mini_companion_invalid_question)
                    return@setOnClickListener
                }
                if (openClaude(target, R.string.mini_companion_draft_unavailable)) dialog.dismiss()
            }
        }

        fun pageChanged() {
            if (draftAddress != null && draftAddress != currentAddress()) dismissDraft()
        }

        fun dismissDraft() {
            draftDialog?.dismiss()
        }

        fun refresh() {
            statusText.setText(status)
            start.setText(if (serverPaused || session != null) R.string.mini_watch_resume else R.string.mini_watch_start)
            // Keep the row geometry stable through the DOWN event that pauses page commands.
            start.visibility = if (status == R.string.mini_watch_live || status == R.string.mini_watch_starting) INVISIBLE else VISIBLE
            shareActions.visibility = if (attachment != null) VISIBLE else GONE
            stop.visibility = if (canStop(selectedId)) VISIBLE else GONE
        }
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            companion = this
            refresh()
        }
        override fun onDetachedFromWindow() {
            if (companion === this) companion = null
            dismissDraft()
            super.onDetachedFromWindow()
        }
        override fun close() { dismissDraft() }
        private fun button(label: Int, action: () -> Unit) = Button(activity).apply {
            setText(label)
            minimumHeight = (48 * resources.displayMetrics.density).toInt()
            minWidth = minimumHeight
            isAllCaps = false
            setOnClickListener { action() }
        }
    }
}
