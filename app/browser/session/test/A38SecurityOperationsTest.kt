package io.github.mymayankyadav.lemma.browser.drive

import java.time.Instant
import org.lemma.browser.shell.companion.drive.CaseRef
import org.lemma.browser.shell.companion.drive.DecisionOutcome
import org.lemma.browser.shell.companion.drive.JoinRef
import org.lemma.browser.shell.companion.drive.NominationRef
import org.lemma.browser.shell.companion.drive.ParticipantRef

object A38SecurityOperationsTest {
    private val start = Instant.parse("2026-12-15T12:00:00Z")
    private val appointment = OwnerOperationCard(
        "task_1234", "security-appointment-v1", "nomination_1234", 1, "a".repeat(64), 5, start.plusSeconds(300),
    )
    private val preview = OwnerOperationCard(
        "task_1234", "security-case-release-v1", "case_1234", 1, "b".repeat(64), 5,
        start.plusSeconds(120), appointment.ref,
    )

    private fun previewDigestBound() {
        val gate = OwnerOperationGate { start }
        for (changed in listOf(
            preview.copy(digest = "c".repeat(64)),
            preview.copy(task = "task_5678"),
            preview.copy(ref = "case_5678"),
            preview.copy(revision = 2),
            preview.copy(generation = 6),
            preview.copy(appointmentRef = "nomination_5678"),
            preview.copy(expiresAt = start.plusSeconds(121)),
            null,
        )) {
            val pending = checkNotNull(gate.begin(preview, "release"))
            check(!gate.consume(pending, changed))
        }
        val pending = checkNotNull(gate.begin(preview, "release"))
        check(gate.begin(preview, "release") == null)
        check(gate.consume(pending, preview))
        check(!gate.consume(pending, preview))
        check(gate.begin(preview, "release") == null)
        val clarified = preview.copy(revision = 2, digest = "c".repeat(64))
        val next = checkNotNull(gate.begin(clarified, "release"))
        check(gate.consume(next, clarified))
    }

    private fun expiredInvitation() {
        var clock = start
        val gate = OwnerOperationGate { clock }
        val pending = checkNotNull(gate.begin(appointment, "confirm"))
        clock = appointment.expiresAt
        check(!gate.consume(pending, appointment))
        check(gate.begin(appointment, "confirm") == null)
        check(gate.begin(appointment, "decline") == null)
    }

    private fun revokeDuringUnlock() {
        val gate = OwnerOperationGate { start }
        val pending = checkNotNull(gate.begin(preview, "release"))
        val calls = mutableListOf<String>()
        val operations = ParticipantOperations(OwnerOperation { domain, ref, action, revision, _ ->
            check(domain == appointment.domain && ref == appointment.ref && action == "revoke" && revision == null)
            val revoke = checkNotNull(gate.begin(appointment, action))
            check(!gate.consume(pending, preview))
            check(gate.consume(revoke, appointment))
            calls.add(action)
        }) { if (it.value == "security_1") NominationRef(appointment.ref) else null }
        operations.revokeParticipant(ParticipantRef("security_1"))
        check(calls == listOf("revoke"))
        check(gate.begin(preview, "release") == null)
        gate.clear()
        val fresh = checkNotNull(gate.begin(preview, "release"))
        val takeover = checkNotNull(gate.begin(preview, "handle_myself"))
        check(!gate.consume(fresh, preview))
        check(gate.consume(takeover, preview))
    }

    private fun cancellationAndStop() {
        val gate = OwnerOperationGate { start }
        val cancelled = checkNotNull(gate.begin(appointment, "confirm"))
        gate.release(cancelled)
        val next = checkNotNull(gate.begin(appointment, "confirm"))
        check(!gate.consume(cancelled, appointment))
        gate.clear()
        check(!gate.consume(next, appointment))
        check(gate.begin(appointment, "release") == null)
        check(gate.begin(preview, "approve") == null)
        check(gate.begin(preview.copy(digest = "bad"), "release") == null)
        check(gate.begin(preview.copy(appointmentRef = null), "release") == null)
        check(gate.begin(preview.copy(revision = 3), "release") == null)
    }

    private fun distinctNativeOperations() {
        val calls = mutableListOf<Triple<String, String, String>>()
        val result = mutableListOf<DecisionOutcome>()
        val submit = OwnerOperation { domain, ref, action, revision, done ->
            check(revision == null)
            calls.add(Triple(domain, ref, action))
            done(DecisionOutcome.REFUSED)
        }
        val security = SecurityOperations(submit)
        val people = ParticipantOperations(submit)
        val nomination = NominationRef(appointment.ref)
        val case = CaseRef(preview.ref)
        security.confirmAppointment(nomination, true) { result.add(it) }
        security.confirmAppointment(nomination, false) { result.add(it) }
        security.releaseCase(case) { result.add(it) }
        security.handleCaseMyself(case)
        people.confirmParticipant(JoinRef("worker_123"), true) { result.add(it) }
        people.confirmParticipant(JoinRef("worker_123"), false) { result.add(it) }
        people.revokeParticipant(ParticipantRef("worker_123"))
        check(result == List(5) { DecisionOutcome.REFUSED })
        check(calls == listOf(
            Triple("security-appointment-v1", nomination.value, "confirm"),
            Triple("security-appointment-v1", nomination.value, "decline"),
            Triple("security-case-release-v1", case.value, "release"),
            Triple("security-case-release-v1", case.value, "handle_myself"),
            Triple("drive-participant-v1", "worker_123", "confirm"),
            Triple("drive-participant-v1", "worker_123", "decline"),
            Triple("drive-participant-v1", "worker_123", "revoke"),
        ))
    }

    @JvmStatic fun main(args: Array<String>) {
        previewDigestBound()
        expiredInvitation()
        revokeDuringUnlock()
        cancellationAndStop()
        distinctNativeOperations()
        println("A38_SECURITY_OPERATIONS_PASS")
    }
}
