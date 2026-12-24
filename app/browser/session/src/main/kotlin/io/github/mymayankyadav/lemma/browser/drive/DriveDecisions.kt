package io.github.mymayankyadav.lemma.browser.drive

import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.DecisionOutcome

/** Every signed action starts from the already displayed card. One prompt, one fresh check, one send. */
internal class DriveDecisions(
    private val worker: Executor,
    private val main: Executor,
    private val present: () -> Boolean,
    private val presented: (String, String) -> OwnerOperationCard?,
    private val recheck: (OwnerOperationCard) -> Boolean,
    private val authenticate: (OwnerOperationCard, String, () -> Boolean, (JSONObject?) -> Unit) -> Unit,
    private val send: (JSONObject, () -> Boolean) -> Boolean,
    private val changed: () -> Unit,
    private val now: () -> Instant = Instant::now,
    private val recheckRevoke: (OwnerOperationCard) -> Boolean = recheck,
) : OwnerOperation, GrantOperation, AutoCloseable {
    private val gate = OwnerOperationGate(now)
    @Volatile private var closed = false

    override fun submit(domain: String, ref: String, action: String, revision: Int?, done: (DecisionOutcome) -> Unit) {
        val card = presented(domain, ref) ?: return done(DecisionOutcome.CHANGED)
        if (card.scope != null || revision != null && card.revision != revision ||
            domain == "drive-decision-v1" && revision == null) return done(DecisionOutcome.CHANGED)
        begin(card, action, done)
    }

    override fun grant(card: OwnerOperationCard, done: (DecisionOutcome) -> Unit) {
        if (card.domain != "drive-participant-v1" || card.scope == null) return done(DecisionOutcome.REFUSED)
        begin(card, "grant_scope", done)
    }

    private fun begin(card: OwnerOperationCard, action: String, done: (DecisionOutcome) -> Unit) {
        val origin = card.copy(scope = null)
        fun current() = !closed && now() < card.expiresAt && present() && presented(card.domain, card.displayedRef) == origin
        fun fresh() = if (action == "revoke") recheckRevoke(card) else recheck(card)
        if (!current()) return done(DecisionOutcome.CHANGED)
        val ticket = gate.begin(card, action) ?: return done(DecisionOutcome.REFUSED)
        val completed = AtomicBoolean()
        fun finish(outcome: DecisionOutcome) {
            if (!completed.compareAndSet(false, true)) return
            main.execute {
                if (!closed) {
                    done(outcome)
                    changed()
                }
            }
        }
        fun cancel() {
            gate.release(ticket)
            finish(if (now() >= card.expiresAt) DecisionOutcome.EXPIRED else DecisionOutcome.CHANGED)
        }
        val authenticated = AtomicBoolean()
        worker.execute {
            if (!runCatching { current() && fresh() && current() }.getOrDefault(false)) return@execute cancel()
            main.execute prompt@{
                if (!current()) return@prompt cancel()
                try {
                    authenticate(card, action, ::current) response@{ signed ->
                        if (!authenticated.compareAndSet(false, true)) return@response
                        if (signed == null || !current()) return@response cancel()
                        worker.execute dispatch@{
                            val live = runCatching { current() && fresh() && current() }.getOrDefault(false)
                            if (!gate.consume(ticket, card.takeIf { live })) return@dispatch finish(DecisionOutcome.CHANGED)
                            if (!current()) {
                                gate.unconfirmed(ticket)
                                return@dispatch finish(DecisionOutcome.CHANGED)
                            }
                            // A network failure is ambiguous. Only a Revoke may be signed and sent a second time.
                            val accepted = runCatching { send(signed, ::current) }.getOrDefault(false)
                            if (!accepted) gate.unconfirmed(ticket)
                            finish(if (accepted) DecisionOutcome.ACCEPTED else DecisionOutcome.UNAVAILABLE)
                        }
                    }
                } catch (_: Exception) { if (authenticated.compareAndSet(false, true)) cancel() }
            }
        }
    }

    override fun close() {
        closed = true
        gate.clear()
    }
}

/** A sheet closes with its tap but keeps the window's focus for a moment. [settled] runs the action once the browser
 * window has the focus back, or at its deadline, when DriveDecisions refuses it. */
internal class AfterSheet(
    private val decisions: DriveDecisions,
    private val settled: (() -> Unit) -> Unit,
) : OwnerOperation, GrantOperation {
    override fun submit(domain: String, ref: String, action: String, revision: Int?, done: (DecisionOutcome) -> Unit) =
        settled { decisions.submit(domain, ref, action, revision, done) }
    override fun grant(card: OwnerOperationCard, done: (DecisionOutcome) -> Unit) = settled { decisions.grant(card, done) }
}
