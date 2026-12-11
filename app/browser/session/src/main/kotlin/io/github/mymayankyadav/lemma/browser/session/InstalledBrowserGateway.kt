package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.content.Context
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Attach
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Gateway
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Pause
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Started
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.UpdateRequired
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.OwnerIntentFence
import java.util.function.BooleanSupplier
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.BrowserWindow
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Window
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Lease
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Recipient
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** The on-device host receives a real Core receipt before mounting or subscribing. */
internal class InstalledBrowserGateway(
    private val context: Context,
    private val selectedAddress: () -> String?,
    private val mount: (BrowserBinding, () -> Boolean) -> CompletableFuture<Unit>,
    private val cancelMount: () -> Unit,
    private val pauseMount: () -> Unit,
) : Gateway, AutoCloseable {
    internal data class BrowserBinding(
        val gateway: AndroidLifeGateway,
        val connection: Connection,
        val window: BrowserWindow,
        val setup: Setup,
        val address: URI?,
        val policy: BrowserSessionPolicy,
    ) {
        val permit: Permit get() = window.approval().permit()
        @Volatile private var commands: Window? = null

        fun openCommands(recipient: Recipient): Window = connection.commands().open(window.approval(), recipient).also {
            commands = it
        }

        fun commandsActive() = commands?.active() == true

        fun started() = Started(permit, window.attachment()?.let {
            Attach(it.code(), it.reference(), it.expires())
        })
    }

    internal data class PendingRequest(val access: AccessRequest, val current: () -> Boolean)

    private val worker = Executors.newSingleThreadExecutor { action -> Thread(action, "lemma-browser-session") }
    private val attempt = AtomicLong()
    private val window = AtomicReference<BrowserBinding?>()
    private val running = AtomicReference<BrowserBinding?>()
    private val siteAccess = AtomicReference<SiteAccessBinding.Binding?>()
    @Volatile private var siteAccessOwner = BooleanSupplier { false }
    @Volatile private var lastConnection: Connection? = null
    @Volatile private var closed = false

    fun hasStartPage(): Boolean = SessionPage.selected(selectedAddress()) != null

    override fun start(setup: Setup): CompletableFuture<Started> {
        val address = SessionPage.selected(selectedAddress())
            ?: return failed(IllegalStateException("Open an HTTPS page before starting a session"))
        val gateway = try { runtime() } catch (failure: Exception) { return failed(failure) }
        val intent = try { gateway.beginOwnerIntent() } catch (failure: Exception) { return failed(failure) }
        val request = attempt.incrementAndGet()
        return prepare(request, intent) {
            check(intent.asBoolean)
            val connection = gateway.connect()
            lastConnection = connection
            check(current(request))
            val authorization = connection.commands().beginAuthorization(intent)
            check(current(request))
            val window = gateway.startBrowser(connection, authorization, setup.mode(), setup.request(), setup.client(),
                setup.task(), setup.preset(), setup.history())
            bind(gateway, connection, window, setup, address)
        }
    }

    override fun resume(paused: Started): CompletableFuture<Started> {
        val previous = try { binding(paused.permit()) } catch (failure: Exception) { return failed(failure) }
        val intent = try { previous.gateway.beginOwnerIntent() } catch (failure: Exception) { return failed(failure) }
        val request = attempt.incrementAndGet()
        return prepare(request, intent) {
            check(intent.asBoolean)
            check(current(request) && previous.gateway.current(previous.connection))
            val authorization = previous.connection.commands().beginAuthorization(intent)
            check(current(request))
            val window = previous.gateway.resumeBrowser(previous.connection, authorization, previous.window)
            bind(previous.gateway, previous.connection, window, previous.setup, null, previous.policy.siteAccess)
        }
    }

    override fun approveAttach(session: UUID, reference: String, request: UUID, client: UUID): CompletableFuture<UUID> =
        CompletableFuture.supplyAsync({
            access {
                val current = checkNotNull(window.get()?.takeIf { it.permit.session() == session })
                check(current.window.attachment()?.reference() == reference && current.window.approval().current())
                current.gateway.approveBrowserAttach(current.connection, current.window, request, client)
            }
        }, worker)

    override fun connect(permit: Permit, kit: Recipient): Lease {
        val current = binding(permit)
        check(current.gateway.current(current.connection))
        val lease = current.openCommands(kit)
        running.set(current)
        try {
            current.policy.siteAccess?.attach()
            return lease
        } catch (failure: RuntimeException) {
            running.compareAndSet(current, null)
            lease.close()
            throw failure
        }
    }

    override fun pause(session: UUID, reason: Pause) {
        BrowserSecureFillBinding.clear(context)
        val current = window.get()?.takeIf { it.permit.session() == session } ?: return
        running.compareAndSet(current, null)
        current.policy.siteAccess?.cancelPending()
        if (reason == Pause.EXPIRED) sessionEnded(session)
        pauseCore(current, reason == Pause.TAKE_OVER)
    }

    override fun sessionEnded(session: UUID) {
        val current = window.get()?.takeIf { it.permit.session() == session } ?: return
        running.compareAndSet(current, null)
        if (window.compareAndSet(current, null)) runCatching { current.policy.siteAccess?.end() }
    }

    override fun cancelPending() {
        BrowserSecureFillBinding.clear(context)
        attempt.incrementAndGet()
        siteAccess.get()?.cancelPending()
        pauseMount()
    }

    override fun stop() {
        BrowserSecureFillBinding.clear(context)
        attempt.incrementAndGet()
        val gateway = AndroidLifeGateway.instance()
        val connection = lastConnection
        gateway?.stopLocal()
        running.set(null)
        window.set(null)
        runCatching { siteAccess.get()?.end() }
        cancelMount()
        if (gateway != null && connection != null) worker.execute {
            runCatching { gateway.notifyCoreOfStop(connection) }
        }
    }

    fun pendingRequest(id: UUID): CompletableFuture<PendingRequest?> = CompletableFuture.supplyAsync({
        access {
            val runtime = runtime()
            val connection = runtime.connect()
            lastConnection = connection
            runtime.requests(connection).singleOrNull { it.id() == id && it.mode() != Mode.LOOKUP }?.let {
                PendingRequest(it) { runtime.current(connection) && java.time.Instant.now().isBefore(it.expires()) }
            }
        }
    }, worker)

    override fun close() {
        BrowserSecureFillBinding.clear(context)
        closed = true
        attempt.incrementAndGet()
        running.set(null)
        window.set(null)
        runCatching { siteAccess.getAndSet(null)?.close() }
        worker.shutdown()
    }

    override fun bindSiteAccessOwner(present: BooleanSupplier) { siteAccessOwner = present }

    override fun siteAccessAuthenticating() = siteAccess.get()?.authenticating() == true

    override fun siteAccessObscuresPage() = siteAccess.get()?.obscuresPage() == true

    private fun prepare(request: Long, intent: BooleanSupplier, load: () -> BrowserBinding): CompletableFuture<Started> =
        OwnerIntentFence.submit(intent, worker) { access(load) }.thenCompose { prepared ->
            val isCurrent = { current(request) && prepared.window.approval().current() }
            var secureFill: BrowserSecureFillBinding? = null
            try {
                check(isCurrent())
                secureFill = BrowserSecureFillBinding.install(context, prepared)
                mount(prepared, isCurrent).thenApply {
                    check(isCurrent())
                    window.set(prepared)
                    val access = prepared.policy.siteAccess
                    val prior = siteAccess.getAndSet(access)
                    if (prior !== access) runCatching { prior?.close() }
                    prepared.started()
                }.whenComplete { _, failure -> if (failure != null) {
                    secureFill?.let { BrowserSecureFillBinding.clear(context, it) }
                    discard(prepared)
                } }
            } catch (failure: RuntimeException) {
                secureFill?.let { BrowserSecureFillBinding.clear(context, it) }
                discard(prepared)
                CompletableFuture<Started>().apply { completeExceptionally(failure) }
            }
        }

    private fun bind(
        gateway: AndroidLifeGateway,
        connection: Connection,
        window: BrowserWindow,
        setup: Setup,
        address: URI?,
        priorAccess: SiteAccessBinding.Binding? = null,
    ): BrowserBinding {
        val permit = window.approval().permit()
        val session = permit.session()
        return try {
            val policy = BrowserSessionPolicy.load(context, gateway, connection, session, setup) { defaults, rules ->
                priorAccess ?: (context as? Activity)?.let { activity ->
                    SiteAccessBinding.open(activity, gateway, connection, session, permit.ends(), defaults,
                        object : SiteAccessBinding.InstalledRules {
                            override fun blockSite(origin: String) = rules.blockSite(origin)
                            override fun siteBlocked(origin: String) = rules.siteBlocked(origin)
                        }, setup.task(), permit.mode() == Mode.DRIVE, {
                            val active = running.get()
                            active != null && active.permit.session() == session && active.connection === connection &&
                                active.window.approval().current() && siteAccessOwner.asBoolean
                        }, worker)
                }
            }
            BrowserBinding(gateway, connection, window, setup, address, policy)
        } catch (failure: Exception) {
            runCatching { gateway.pauseBrowser(connection, session, false) }
            throw failure
        }
    }

    private fun binding(permit: Permit): BrowserBinding {
        val current = checkNotNull(window.get())
        check(current.permit === permit)
        return current
    }

    private fun pauseCore(binding: BrowserBinding, handedOver: Boolean) {
        if (!worker.isShutdown) worker.execute {
            runCatching { binding.gateway.pauseBrowser(binding.connection, binding.permit.session(), handedOver) }
        }
    }

    private fun discard(binding: BrowserBinding) {
        val access = binding.policy.siteAccess
        if (access !== siteAccess.get()) runCatching { access?.close() }
        pauseCore(binding, false)
    }

    private fun current(request: Long) = !closed && attempt.get() == request

    private fun runtime() = AndroidLifeGateway.instance() ?: throw UpdateRequired(null)

    // CompletableFuture.failedFuture is API 31; this path also runs on supported API 26–30 devices.
    private fun <T> failed(failure: Throwable) = CompletableFuture<T>().apply { completeExceptionally(failure) }

    private fun <T> access(call: () -> T): T = try {
        call()
    } catch (required: AndroidLifeGateway.UpdateRequired) {
        throw UpdateRequired(required)
    }
}
