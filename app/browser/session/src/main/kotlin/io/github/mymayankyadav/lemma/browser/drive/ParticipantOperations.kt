package io.github.mymayankyadav.lemma.browser.drive

import org.lemma.browser.shell.companion.drive.DecisionOutcome
import org.lemma.browser.shell.companion.drive.JoinRef
import org.lemma.browser.shell.companion.drive.NominationRef
import org.lemma.browser.shell.companion.drive.ParticipantRef

internal class ParticipantOperations(
    private val decisions: OwnerOperation,
    private val securityAppointment: (ParticipantRef) -> NominationRef? = { null },
) {
    fun confirmParticipant(join: JoinRef, allow: Boolean, done: (DecisionOutcome) -> Unit) =
        decisions.submit("drive-participant-v1", join.value, if (allow) "confirm" else "decline", null, done)

    fun revokeParticipant(participant: ParticipantRef, done: (DecisionOutcome) -> Unit = {}) {
        // Security has its own appointment digest and epoch. An ordinary
        // participant statement cannot revoke or grant a Security appointment.
        val appointment = securityAppointment(participant)
        if (appointment == null) {
            decisions.submit("drive-participant-v1", participant.value, "revoke", null, done)
        } else {
            decisions.submit(APPOINTMENT, appointment.value, "revoke", null, done)
        }
    }
}
