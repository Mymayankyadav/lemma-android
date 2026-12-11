package io.github.mymayankyadav.lemma.browser.features

import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.session.SessionPage
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBinding
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.keys.CompanionUploadSigner
import org.json.JSONObject
import org.lemma.browser.rules.Origin
import org.lemma.browser.shell.companion.CompanionAttachOffer
import org.lemma.browser.shell.companion.CompanionAttachment
import org.lemma.browser.shell.companion.CompanionEvent
import org.lemma.browser.shell.companion.CompanionSendAuthority
import org.lemma.browser.shell.companion.CompanionTransport
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier

internal class CompanionRelay private constructor(
    private val context: BrowserFeatureContext,
    private val activity: BrowserActivity,
    private val gateway: AndroidLifeGateway,
    private val core: CoreAccess,
) : CompanionTransport {
    private data class Gesture(val group: String, val page: Pair<String, String>, val owner: UUID,
        val authSession: UUID, val intent: BooleanSupplier)

    private data class Send(val gesture: Gesture, val connection: AndroidLifeGateway.Connection,
        val authority: CompanionSendAuthority, val captures: MutableMap<UUID, Set<Origin>> = mutableMapOf())

    private data class Reservation(val gesture: Gesture, val session: UUID)

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { work -> Thread(work, "lemma-companion-send") }
    private var visible = false
    private var observed = false
    private var send: Send? = null
    private var reservation: Reservation? = null
    private var cancelPending: (() -> Unit)? = null

    override fun observe(receive: (CompanionEvent) -> Unit): AutoCloseable {
        check(!observed && !io.isShutdown)
        observed = true
        // There is no confirmed attachment to replay on a Personal shell at this Kit/gateway revision.
        return AutoCloseable {
            observed = false
            ownerVisibility(false)
            io.shutdownNow()
        }
    }

    override fun ownerVisibility(visible: Boolean) {
        this.visible = visible
        if (!visible) invalidate()
    }

    override fun offerAttachCode(group: String): CompletableFuture<CompanionAttachOffer> =
        failed(IllegalStateException("Live Companion requires an updated phone relay"))

    override fun stop(group: String, attachment: CompanionAttachment) {
        val current = send ?: return
        if (current.gesture.group != group || current.authority.sessionId != attachment.sessionId ||
            current.authority.attachmentVersion != attachment.version) return
        invalidate()
        if (gateway.stopLocal(current.connection)) {
            CompletableFuture.runAsync { gateway.notifyCoreOfStop(current.connection) }
        }
    }

    private fun invalidate() {
        reservation = null
        send = null
        cancelPending?.invoke()
    }

    override fun sendAuthority(group: String, attachment: CompanionAttachment?): CompletableFuture<CompanionSendAuthority> {
        if (attachment != null) return failed(IllegalStateException("No confirmed Personal attachment"))
        return try {
            val page = checkNotNull(activity.companionPage(context))
            check(visible && observed && cancelPending == null)
            val identity = checkNotNull(core.current())
            // Capture the account-wide Stop fence on the owner gesture before queueing enrollment or I/O.
            val gesture = Gesture(group, page, identity.owner(), identity.sessionId(), gateway.beginOwnerIntent())
            val session = reservation?.takeIf { it.gesture.group == group && it.gesture.page == page &&
                it.gesture.owner == gesture.owner && it.gesture.authSession == gesture.authSession &&
                it.gesture.intent.asBoolean }?.session ?: UUID.randomUUID()
            reservation = Reservation(gesture, session)
            send = null
            submit(gesture) { request ->
                val connection = gateway.connect()
                check(connection.phone().owner() == gesture.owner && connection.phone().authSession() == gesture.authSession)
                val device = connection.keys().device()
                val authority = request.authority(core, gesture.owner, gesture.authSession, session, device) {
                    allowed(gesture, connection, request)
                }
                check(authority.attachmentVersion == null)
                Send(gesture, connection, authority)
            }.thenApply { frozen -> send = frozen; frozen.authority }
        } catch (failure: Exception) {
            failed(failure)
        }
    }

    override fun signedUpload(requestJson: String): CompletableFuture<String?> {
        val current = send ?: return failed(IllegalStateException("Send has ended"))
        return upload(current, requestJson, null)
    }

    override fun ownerMessage(sessionId: UUID, eventId: UUID, eventJson: String): CompletableFuture<Unit> {
        val current = send?.takeIf { it.authority.sessionId == sessionId && it.authority.attachmentVersion != null }
            ?: return failed(IllegalStateException("No confirmed Personal attachment"))
        return try {
            val exact = CompanionUploadWire.ownerMessage(current.authority, eventId, eventJson)
            upload(current, exact, eventId).thenApply { check(it == null); Unit }
        } catch (failure: Exception) {
            failed(failure)
        }
    }

    private fun upload(current: Send, exact: String, ownerEvent: UUID?): CompletableFuture<String?> =
        submit(current.gesture) { request ->
            val authority = current.authority
            val item = CompanionUploadWire.identify(authority, exact)
            require(if (ownerEvent == null) item.kind != "owner_message" else item.kind == "owner_message" && item.id == ownerEvent)
            val capture = if (item.kind == "capture") JSONObject(exact).getJSONObject("capture") else null
            val source = capture?.getString("url")?.takeIf(String::isNotEmpty)
            check(capture == null || source != null || capture.getString("kind") == "file")
            val sources = mutableSetOf(checkNotNull(origin(current.gesture.page.second)))
            if (source != null) sources.add(checkNotNull(origin(source)))
            if (item.kind == "handoff_turn") {
                val label = JSONObject(exact).getJSONObject("turn").getString("url")
                if (label.isNotEmpty()) sources.add(checkNotNull(origin(label)))
            }
            if (item.kind != "capture") {
                val parent = if (item.kind == "owner_message") "message" else "turn"
                val captures = JSONObject(exact).getJSONObject(parent).getJSONArray("capture_ids")
                for (index in 0 until captures.length()) {
                    val id = UUID.fromString(captures.getString(index))
                    sources.addAll(checkNotNull(current.captures[id]) { "Capture was not committed in this Send" })
                }
            }
            fun policy(): BooleanSupplier {
                check(allowed(current.gesture, current.connection, request))
                return SiteAccessBinding.companionRead(core, gateway, current.connection, authority.sessionId, sources)
            }
            var read = policy()
            val active = { allowed(current.gesture, current.connection, request) && read.asBoolean }
            check(active())
            val signature = CompanionUploadSigner.sign(activity.applicationContext, gateway, current.connection,
                item.id, authority.sessionId, exact, BooleanSupplier(active))
            // Signing can outlive a revision or grant. Reacquire the verified policy before opening the edge socket.
            read = policy()
            request.upload(core, authority.ownerId, current.gesture.authSession, exact, signature, item.kind, active)
                .also { if (item.kind == "capture") current.captures[item.id] = sources.toSet() }
        }

    private fun allowed(gesture: Gesture, connection: AndroidLifeGateway.Connection, request: CompanionRequest): Boolean {
        if (!request.current || !gesture.intent.asBoolean || !gateway.current(connection)) return false
        // UI state belongs to the Activity thread. Never read the view tree from the network worker.
        val visiblePage = FutureTask { visible && observed && activity.companionPage(context) == gesture.page }
        main.post(visiblePage)
        return runCatching { visiblePage.get(800, TimeUnit.MILLISECONDS) }.getOrDefault(false) && request.current
    }

    private fun <T> submit(gesture: Gesture, work: (CompanionRequest) -> T): CompletableFuture<T> {
        if (Looper.myLooper() != main.looper || cancelPending != null || !observed || !visible ||
            activity.companionPage(context) != gesture.page || !gesture.intent.asBoolean) {
            return failed(IllegalStateException("The owner Send is no longer active"))
        }
        val result = CompletableFuture<T>()
        val request = CompanionRequest()
        val cancel = {
            request.cancel()
            cancelPending = null
            result.completeExceptionally(IllegalStateException("The owner Send has ended"))
            Unit
        }
        cancelPending = cancel
        val watch = object : Runnable {
            override fun run() {
                if (!request.current || result.isDone) return
                if (!visible || !observed || activity.companionPage(context) != gesture.page || !gesture.intent.asBoolean) cancel()
                else main.postDelayed(this, 200)
            }
        }
        main.post(watch)
        io.execute {
            val value = runCatching { check(request.current && gesture.intent.asBoolean); work(request) }
            main.post {
                main.removeCallbacks(watch)
                if (!result.isDone) {
                    if (activity.companionPage(context) != gesture.page || !request.current || !gesture.intent.asBoolean) cancel()
                    else {
                        cancelPending = null
                        value.fold(result::complete, result::completeExceptionally)
                    }
                }
            }
        }
        return result
    }

    companion object {
        fun forPersonal(c: BrowserFeatureContext): CompanionRelay? {
            if (Build.VERSION.SDK_INT < 30) return null
            val activity = c.activity as? BrowserActivity ?: return null
            val gateway = AndroidLifeGateway.instance() ?: return null
            val core = CompanionCore.access ?: return null
            if (core.current() == null) return null
            return CompanionRelay(c, activity, gateway, core)
        }

        private fun origin(address: String): Origin? = SessionPage.selected(address)?.let(SessionPage::origin)

        private fun <T> failed(error: Throwable) = CompletableFuture<T>().apply { completeExceptionally(error) }
    }
}
