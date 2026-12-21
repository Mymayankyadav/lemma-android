package io.github.mymayankyadav.lemma.browser.drive.wake

import java.time.Instant
import java.util.UUID
import org.json.JSONObject

/** Short-lived references supplied only by the current first-party session. Never put them in an alarm. */
internal data class ScheduledStart(
    val ticket: WakeTicket, val participant: String, val bindingId: String, val input: String,
) {
    init {
        require(ticket.need == Need.START)
        require(listOf(participant, bindingId, input).all { it.matches(Regex("[A-Za-z0-9_-]{8,96}")) })
    }

    /** The service owns workflow_start and its slot constraint. A retry must use the identical slot. */
    fun submit(expected: WakeTicket, now: Long, workflowStart: (JSONObject) -> String?): Boolean {
        if (ticket != expected || now < ticket.due || ticket.expired(now) != null) return false
        val args = JSONObject().put("p_task", ticket.task).put("p_plan", ticket.plan)
            .put("p_revision", ticket.revision).put("p_slot", ticket.slot)
            .put("p_due", Instant.ofEpochMilli(ticket.due).toString()).put("p_participant", participant)
            .put("p_binding", bindingId).put("p_grant_expires", Instant.ofEpochMilli(ticket.grantUntil).toString())
            .put("p_input_ref", input).put("p_scheduled", true)
        val receipt = workflowStart(args) ?: return false
        return runCatching { UUID.fromString(receipt).toString() == receipt }.getOrDefault(false)
    }
}
