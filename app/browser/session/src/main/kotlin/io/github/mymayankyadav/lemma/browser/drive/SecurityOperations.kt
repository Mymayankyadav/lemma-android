package io.github.mymayankyadav.lemma.browser.drive

import java.time.Instant
import org.lemma.browser.shell.companion.drive.CaseRef
import org.lemma.browser.shell.companion.drive.DecisionOutcome
import org.lemma.browser.shell.companion.drive.NominationRef

/** The only implementation in the host is DriveDecisions. It owns the screen
 * lock and signs the exact bytes of the operation the Owner saw. */
internal fun interface OwnerOperation {
    fun submit(domain: String, ref: String, action: String, revision: Int?, done: (DecisionOutcome) -> Unit)
}

internal class SecurityOperations(private val decisions: OwnerOperation) {
    fun confirmAppointment(nomination: NominationRef, allow: Boolean, done: (DecisionOutcome) -> Unit) =
        decisions.submit(APPOINTMENT, nomination.value, if (allow) "confirm" else "decline", null, done)

    fun releaseCase(case: CaseRef, done: (DecisionOutcome) -> Unit) =
        decisions.submit(CASE_RELEASE, case.value, "release", null, done)

    fun handleCaseMyself(case: CaseRef) =
        decisions.submit(CASE_RELEASE, case.value, "handle_myself", null) {}
}

internal const val APPOINTMENT = "security-appointment-v1"
internal const val CASE_RELEASE = "security-case-release-v1"

/** Immutable status captured when rendering the card. The preview digest is
 * supplied by core, which also verifies its live binding at release time. */
internal data class OwnerOperationCard(
    val task: String,
    val domain: String,
    val ref: String,
    val revision: Int,
    val digest: String,
    val generation: Int,
    val expiresAt: Instant,
    val appointmentRef: String? = null,
    val scope: String? = null,
    val candidate: WorkflowSave? = null,
    // Never serialized. Only the canonical ref above belongs in an approval frame.
    val caseHandle: CaseRef? = null,
) {
    val displayedRef: String get() = caseHandle?.value ?: ref
}

/** Session memory only. All entry points can run on either side of a
 * screen-lock callback. A revoked appointment also invalidates its case. */
internal class OwnerOperationGate(private val now: () -> Instant = Instant::now) {
    internal class Ticket internal constructor(val card: OwnerOperationCard, val action: String)
    private data class Key(val task: String, val generation: Int, val domain: String, val ref: String)
    private data class Attempt(val key: Key, val revision: Int, val ending: Boolean, val scope: String?)

    private val pending = mutableMapOf<Attempt, Ticket>()
    private val sent = mutableSetOf<Attempt>()
    private val closed = mutableSetOf<Key>()
    private val reference = Regex("[A-Za-z0-9_-]{8,96}")
    private val digest = Regex("[0-9a-f]{64}")

    private fun OwnerOperationCard.key() = Key(task, generation, domain, ref)
    private fun OwnerOperationCard.parent(): Key? =
        appointmentRef?.let { Key(task, generation, APPOINTMENT, it) }

    private fun Ticket.attempt() = Attempt(card.key(), card.revision,
        action == "revoke" || action == "replace" || action == "handle_myself", card.scope)

    private fun valid(card: OwnerOperationCard, action: String): Boolean {
        if (card.revision < 1 || card.generation < 0 || !reference.matches(card.task) ||
            !reference.matches(card.ref) || !digest.matches(card.digest) || now() >= card.expiresAt) return false
        if (card.candidate != null && card.domain != "drive-decision-v1") return false
        if ((action == "grant_scope") != (card.scope != null)) return false
        return when (card.domain) {
            CASE_RELEASE -> card.appointmentRef?.matches(reference) == true &&
                card.revision <= 2 && action in setOf("release", "handle_myself")
            APPOINTMENT -> action in setOf("confirm", "decline", "revoke", "replace")
            "drive-participant-v1" -> action in setOf("confirm", "decline", "revoke", "grant_scope")
            "drive-decision-v1" -> action == "approve" || action == "deny"
            else -> false
        }
    }

    @Synchronized fun begin(card: OwnerOperationCard, action: String): Ticket? {
        if (!valid(card, action)) return null
        val ticket = Ticket(card, action)
        val attempt = ticket.attempt()
        if (attempt in pending || attempt in sent || card.parent() in closed) return null
        if (attempt.ending) {
            // Cancel older callbacks before beginning a new authentication.
            closed.add(attempt.key)
            pending.entries.removeAll { (other, claim) ->
                other.key == attempt.key || claim.card.parent() == attempt.key
            }
        } else if (attempt.key in closed) return null
        pending[attempt] = ticket
        return ticket
    }

    /** Called once with the freshly resolved card after Owner authentication.
     * A missing live target, navigation, expiry or changed preview sends nothing. */
    @Synchronized fun consume(ticket: Ticket, current: OwnerOperationCard?): Boolean {
        val attempt = ticket.attempt()
        if (pending[attempt] !== ticket) return false
        pending.remove(attempt)
        if (current != ticket.card || now() >= ticket.card.expiresAt) return false
        return sent.add(attempt)
    }

    /** Core did not confirm a send. Only a Revoke may be sent again, because it can only remove access. Older
     * claims on the same card stay closed. */
    @Synchronized fun unconfirmed(ticket: Ticket) {
        if (ticket.action == "revoke") sent.remove(ticket.attempt())
    }

    @Synchronized fun release(ticket: Ticket) {
        val attempt = ticket.attempt()
        if (pending[attempt] === ticket) pending.remove(attempt)
    }

    @Synchronized fun clear() {
        pending.clear()
        sent.clear()
        closed.clear()
    }
}
