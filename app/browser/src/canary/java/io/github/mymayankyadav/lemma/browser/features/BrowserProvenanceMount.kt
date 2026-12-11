package io.github.mymayankyadav.lemma.browser.features

import android.os.Looper
import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBinding.AccountAccess
import io.github.mymayankyadav.lemma.gateway.SiteAccessLease
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.provenance.BrowserProvenance
import org.lemma.browser.shell.provenance.ProvenanceActions
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier

/** Lives only on the visible Personal shell. It never owns the account's lifetime or its denial journal. */
internal class BrowserProvenanceMount(
    private val c: BrowserFeatureContext,
    private val account: AccountAccess,
    private val lease: SiteAccessLease,
    private val stopFence: () -> BooleanSupplier,
    private val visibleTab: () -> ManualTabView.SelectedTab?,
) : AutoCloseable {
    private val pin = account.pin
    private val rules = BrowserProvenancePolicy(lease, pin, account.engine(pin = pin)) { account.personalInputs(it, pin) }
    private val refreshing = AtomicBoolean()
    @Volatile private var retryAfter = 0L
    @Volatile private var tab: ManualTabView.SelectedTab? = null
    private val active = AtomicReference<BrowserProvenancePolicy.Run?>()
    private var run: BrowserProvenancePolicy.Run?
        get() = active.get()
        set(value) = active.set(value)
    @Volatile private var generation = 0L
    @Volatile private var closed = false
    private var ticket = stopFence()

    private val hook: BrowserProvenance
    init {
        require(c.shell.tabGroups != null)
        // BF3 keeps the sink to drain late denials. It must release the Activity and its shell on close.
        val receipt = active
        val audit = provenanceAudit(c.activity.applicationContext, account.audit) { receipt.get()?.current?.invoke() == true }
        val actions = ProvenanceActions(
            openSource = { source -> if (run?.current?.invoke() == true) c.shell.openExternalAddress(source.toASCIIString()) },
            saveToNotes = { note ->
                val selected = tab
                selected != null && run?.current?.invoke() == true &&
                    LemmaCaptures.saveToNotes(c.activity, note.body, selected.address, note.title)
            },
        )
        hook = BrowserProvenance.install(c.activity, c.shell, audit, actions) {
            val source = visibleTab()
            tab = source
            val started = ++generation
            val stop = ticket
            run = if (source == null) null else rules.begin {
                !closed && generation == started && stop.asBoolean && tab == source &&
                    // BF3 acknowledges on main. Also fence tab changes that occurred between UI observations.
                    (Looper.myLooper() != Looper.getMainLooper() || c.shell.selectedPersonalTab() == source)
            }
            run?.policy
        }
    }

    fun belongsTo(candidate: AccountAccess?) = candidate === account && account.pin === pin

    fun update() {
        if (closed) return
        val selected = visibleTab()
        if (tab != selected || !ticket.asBoolean || run?.current?.invoke() == false) {
            stop()
            tab = selected
        }
        if (selected == null || !rules.needsRefresh() || SystemClock.elapsedRealtime() < retryAfter ||
            !refreshing.compareAndSet(false, true)) return
        account.worker.execute {
            try {
                if (!closed) rules.refresh()
            } catch (_: Exception) {
                retryAfter = SystemClock.elapsedRealtime() + 1_000
            } finally { refreshing.set(false) }
        }
    }

    fun stop() {
        generation++
        run = null
        tab = null
        hook.stop()
        ticket = stopFence()
    }

    override fun close() {
        if (closed) return
        closed = true
        run = null
        tab = null
        try {
            hook.close()
        } finally {
            // Kit's stable GET routes retain their last policy sink. Retire both policies and
            // keep only the account journal reachable while BF3 drains delayed denials.
            provenanceAudit(c.activity.applicationContext, account.audit) { false }
        }
    }
}
