package io.github.mymayankyadav.lemma.browser.features

import android.os.Handler
import android.os.Looper
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Attach
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway.BrowserBinding
import io.github.mymayankyadav.lemma.browser.session.SessionPage
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import org.lemma.browser.agent.watch.ViewSessionMode
import org.lemma.browser.approvals.look.Assistant
import org.lemma.browser.shell.omnibox.BrowserChromePreferences
import org.lemma.browser.agent.watch.WatchAudit
import org.lemma.browser.agent.watch.WatchPolicy
import org.lemma.browser.agent.watch.WatchSession
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.rules.Origin
import org.lemma.browser.shell.companion.CompanionAttachOffer
import org.lemma.browser.shell.companion.CompanionAttachment
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** A single owner-started Watch window. BrowserSessionHost owns its A8 approval and command lease. */
internal class CompanionPersonalWatch(
    private val activity: BrowserActivity,
    private val context: BrowserFeatureContext,
    private val gateway: AndroidLifeGateway,
    private val core: CoreAccess,
    private val io: Executor,
    private val visible: () -> Boolean,
    private val revokeSend: () -> Unit,
) {
    private class Offer(val group: String, val page: Pair<String, String>, val owner: UUID, val auth: UUID) {
        val fence = CompanionWatchFence(page)
        val code = CompletableFuture<CompanionAttachOffer>()
        val confirmed = CompletableFuture<CompanionAttachment>()
        var session: BrowserBinding? = null
        var line: Attach? = null
        var grant: UUID? = null
        var confirmationDeadline: Instant? = null
        var probe: CompanionRequest? = null
        var attachment: CompanionAttachment? = null
        var viewWork: Work? = null
        var viewTimedOut = false
    }

    val delivery = CompanionLiveDelivery()
    private val main = Handler(Looper.getMainLooper())
    private var offer: Offer? = null
    private val monitor = object : Runnable {
        override fun run() {
            val started = offer ?: return
            val binding = started.session
            val deadline = started.attachment?.expiresAt ?: started.confirmationDeadline ?: started.line?.expires()
            val authorized = core.current(started.owner, started.auth) != null &&
                (binding == null || gateway.current(binding.connection) && binding.window.approval().current() &&
                    (started.grant == null || binding.commandsActive()))
            if (!started.fence.current(activity.companionPage(context), visible(), authorized, started.grant != null,
                    started.attachment != null, deadline, Instant.now())) {
                activity.endCompanionWatch(this@CompanionPersonalWatch)
                return
            }
            if (started.grant != null && started.attachment == null && started.probe == null) confirm(started)
            if (offer === started) main.postDelayed(this, 200)
        }
    }

    val policy = WatchPolicy { origin, _ -> permitted(origin) }
    val audit = WatchAudit { event ->
        val started = checkNotNull(offer)
        val binding = checkNotNull(started.session)
        check(started.attachment != null && gateway.current(binding.connection))
        binding.policy.recordWatch(event.phase.name, event.count, event.applied)
    }

    fun start(group: String): CompletableFuture<CompanionAttachOffer> {
        val identity = checkNotNull(core.current())
        val page = checkNotNull(activity.companionPage(context))
        check(offer == null && visible())
        val started = Offer(group, page, identity.owner(), identity.sessionId())
        offer = started
        if (!activity.startCompanionWatch(this)) ended()
        else main.post(monitor)
        return started.code
    }

    private fun sameTab(started: Offer): Boolean =
        visible() && started.fence.sameTab(activity.companionPage(context), started.attachment != null)

    private fun permitted(origin: Origin): Boolean {
        val started = offer ?: return false
        val binding = started.session ?: return false
        val state = started.attachment ?: return false
        val page = activity.companionPage(context) ?: return false
        return !started.viewTimedOut && started.viewWork?.active()?.asBoolean != false &&
            visible() && page.first == started.page.first && origin(page.second) == origin &&
            Instant.now().isBefore(state.expiresAt) && gateway.current(binding.connection) &&
            binding.commandsActive() && binding.policy.permitsRead(origin)
    }

    fun mount(binding: BrowserBinding, current: () -> Boolean): CompletableFuture<Unit> {
        val reply = CompletableFuture<Unit>()
        val started = offer
        fun valid() = started != null && offer === started && binding.permit.mode() == Mode.WATCH &&
            binding.connection.phone().owner() == started.owner && binding.connection.phone().authSession() == started.auth &&
            sameTab(started) && current() && origin(started.page.second)?.let(binding.policy::permitsRead) == true
        try {
            check(valid())
            // The pinned Kit mounts BF4 on this tab when it receives the confirmed LIVE event.
            // Prime its shared Personal runtime with A8's durable network audit delegate first.
            WatchSession.install(InstalledDriveRuntime.personalRuntime(activity), networkAudit = binding.policy.networkAudit)
                .accept({ extension ->
                    try {
                        check(extension != null && valid())
                        checkNotNull(started).session = binding
                        reply.complete(Unit)
                    } catch (error: Exception) { reply.completeExceptionally(error) }
                }, { error -> reply.completeExceptionally(error ?: IllegalStateException("Watch is unavailable")) })
        } catch (error: Exception) { reply.completeExceptionally(error) }
        return reply
    }

    fun offered(permit: Permit, line: Attach) {
        val started = offer ?: return
        if (started.session?.permit != permit || !sameTab(started)) return
        started.line = line
        started.code.complete(CompanionAttachOffer(line.code(), line.expires()))
    }

    fun mayAttach(work: Work): Boolean {
        val started = offer ?: return false
        val binding = started.session ?: return false
        return started.grant == null && CompanionWatchFence.attachWork(binding.permit, work) &&
            sameTab(started) && gateway.current(binding.connection) && binding.commandsActive()
    }

    fun accepted(work: Work) {
        val started = checkNotNull(offer)
        started.grant = checkNotNull(work.command().grant())
        started.confirmationDeadline = work.command().expires()
        // Core creates browser_bindings after it receives the signed ATTACH receipt.
        // Do not block returning that receipt, or infer an attachment version from the offer.
        main.post { if (offer === started && started.probe == null && started.attachment == null) confirm(started) }
    }

    private fun confirm(started: Offer) {
        val binding = started.session ?: return
        val request = CompanionRequest()
        started.probe = request
        val useLine = BrowserChromePreferences(activity).lineLook
        CompletableFuture.supplyAsync({
            val live = { request.current && gateway.current(binding.connection) && binding.commandsActive() }
            val session = binding.permit.session()
            val device = binding.connection.keys().device()
            val authority = request.authority(core, started.owner, started.auth, session, device, live)
            val app = if (useLine && authority.attachmentVersion != null && authority.generation == binding.permit.epoch())
                request.assistant(core, started.owner, started.auth, session, device, live) else Assistant.OTHER
            authority to app
        }, io).whenComplete { result, _ -> main.post {
            if (offer !== started || started.probe !== request) return@post
            started.probe = null
            val (authority, app) = result ?: return@post
            val version = authority.attachmentVersion ?: return@post
            if (core.current(started.owner, started.auth) == null) {
                activity.endCompanionWatch(this)
                return@post
            }
            if (!Instant.now().isBefore(started.confirmationDeadline) || !sameTab(started) || !gateway.current(binding.connection) || !binding.commandsActive() ||
                authority.generation != binding.permit.epoch() || !Instant.now().isBefore(binding.permit.ends())) {
                activity.endCompanionWatch(this)
                return@post
            }
            val state = CompanionAttachment(binding.permit.session(), version, binding.permit.ends(), ViewSessionMode.LIVE, app)
            started.attachment = state
            delivery.confirmed(started.group, started.page.first, state)
            started.confirmed.complete(state)
            if (offer === started && started.attachment === state) activity.watchSurface(this, true)
        } }
    }

    fun matches(group: String, state: CompanionAttachment): Boolean {
        val started = offer ?: return false
        return delivery.matches(group, state) && sameTab(started) &&
            started.session?.let { binding ->
                val access = binding.policy.siteAccess
                gateway.current(binding.connection) && binding.commandsActive() && access != null &&
                    !access.obscuresPage() && access.session.current().asBoolean
            } == true &&
            Instant.now().isBefore(state.expiresAt)
    }

    fun bindingFor(group: String, state: CompanionAttachment): BrowserBinding? =
        offer?.session?.takeIf { matches(group, state) }

    fun stop(group: String, state: CompanionAttachment) {
        if (delivery.matches(group, state)) activity.stopCompanionWatch(this)
    }

    fun hidden() {
        if (offer?.grant != null) activity.endCompanionWatch(this)
    }

    fun paused() {
        val started = offer ?: return
        if (started.grant != null) {
            // BrowserSessionHost has already revoked the lease. Retire events before returning.
            ended()
            main.post { if (offer == null) activity.endCompanionWatch(this) }
        }
    }

    fun ended() {
        val previous = offer ?: return
        offer = null
        main.removeCallbacks(monitor)
        previous.probe?.cancel()
        activity.watchSurface(this, false)
        val failure = IllegalStateException("Companion Watch ended")
        previous.code.completeExceptionally(failure)
        previous.confirmed.completeExceptionally(failure)
        revokeSend()
        delivery.end()
    }

    fun execute(work: Work): CompletableFuture<Outcome> {
        val started = offer
        val binding = started?.session
        if (started == null || binding == null || binding.permit != work.permit() || work.permit().mode() != Mode.WATCH ||
            work.command().session() != binding.permit.session() || started.grant == null ||
            started.grant != work.command().grant() || !work.active().asBoolean) {
            return CompletableFuture.completedFuture(Outcome.refused("owner_required"))
        }
        if (work.command().kind() != Kind.ACT) return CompletableFuture.completedFuture(Outcome.refused("unsupported"))
        return started.confirmed.thenCompose {
            // While a Kit effect is outstanding, its own last-moment policy check must see
            // the same gateway command fence as the dispatcher.
            started.viewWork = work
            val deadline = work.command().expires().minusMillis(500)
            delivery.execute(work.claim().args().getJSONArray("steps"), {
                val origin = activity.companionPage(context)?.second?.let(::origin)
                offer === started && Instant.now().isBefore(deadline) && origin != null && permitted(origin)
            }, { phase, applied -> binding.policy.recordWatch(phase, 1, applied) }, { timeout ->
                val expire = Runnable {
                    // A late Kit callback cannot run a page effect after reporting the missing result.
                    started.viewTimedOut = true
                    timeout.run()
                    // Leave the gateway its signing window. The Kit policy is already closed.
                    main.postDelayed({ if (offer === started) activity.endCompanionWatch(this) }, 500)
                }
                main.postDelayed(expire, Duration.between(Instant.now(), deadline).toMillis().coerceAtLeast(0))
                AutoCloseable { main.removeCallbacks(expire) }
            }).whenComplete { _, _ -> if (started.viewWork === work) started.viewWork = null }
        }
    }

    private fun origin(address: String): Origin? = SessionPage.selected(address)?.let(SessionPage::origin)
}
