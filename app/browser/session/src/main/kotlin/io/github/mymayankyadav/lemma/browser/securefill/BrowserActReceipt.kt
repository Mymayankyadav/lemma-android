package io.github.mymayankyadav.lemma.browser.securefill

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveAuditEvent
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.SecureFillEvidence
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepResult
import org.lemma.browser.rules.Origin
import org.lemma.browser.securefill.FillKind
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** An A18-verified B23 frame. Its raw bytes live only for the current ACT result. */
internal class VerifiedSecureFill(
    val frame: SecureFillFrame,
    val owner: UUID,
    val phone: UUID,
    private val enrollmentId: UUID,
    private val keyId: String,
    signature: ByteArray,
) : AutoCloseable {
    private val digest = MessageDigest.getInstance("SHA-256").digest(frame.bytes).toHexString()
    private val signatureBase64 = Base64.getEncoder().encodeToString(signature)

    fun matches(event: SecureFillEvidence?) =
        event?.stepSummaryDigest == digest && event.signature == signatureBase64

    fun approvalJson() = JSONObject()
        .put("enrollment_id", enrollmentId.toString())
        .put("key_id", keyId)
        .put("frame_json", frame.bytes.toString(Charsets.UTF_8))
        .put("signature_der_base64", signatureBase64)

    override fun close() { frame.bytes.fill(0) }
}

/** Joins the verified frame to the Kit's synchronous guarded outcome for the same command step. */
internal class BrowserActReceipt(private val work: Work, steps: List<DriveStep>) : AutoCloseable {
    private class Filled(val proof: VerifiedSecureFill, val performedAtMillis: Long)

    private val steps = steps.toList()
    private var audited = 0
    private var pending: VerifiedSecureFill? = null
    private val filled = mutableMapOf<Int, Filled>()
    private var closed = false

    @Synchronized
    fun retain(proof: VerifiedSecureFill): Boolean {
        if (closed || pending != null || !work.active().asBoolean) return false
        val step = steps.getOrNull(audited) as? DriveStep.SecureFill ?: return false
        val claim = work.claim().args().optJSONArray("steps")?.optJSONObject(audited) ?: return false
        val command = work.command()
        val frame = proof.frame
        if (proof.owner != command.owner() || proof.phone != command.device() ||
            frame.session != command.session() || frame.session != work.permit().session() ||
            frame.field != step.target || frame.kind != step.secret || claim.opt("kind") != step.action ||
            claim.opt("target_ref") != step.target.ref || claim.opt("fill_kind") != step.secret.wireName ||
            frame.issuedAtMillis < command.issued().toEpochMilli()
        ) return false
        pending = proof
        return true
    }

    @Synchronized
    fun record(event: DriveAuditEvent, performedAtMillis: Long) {
        if (closed) return
        val index = audited++
        val proof = pending ?: return
        pending = null
        val frame = proof.frame
        val step = steps.getOrNull(index)
        if (step is DriveStep.SecureFill && event.kind == step.kind && event.action == step.action &&
            event.outcome == StepOutcome.FILLED && event.tabId == frame.tabId &&
            (event.origin == null || event.origin == frame.origin.value) && proof.matches(event.secureFillEvidence) &&
            performedAtMillis in frame.issuedAtMillis until frame.expiresAtMillis && work.active().asBoolean
        ) filled[index] = Filled(proof, performedAtMillis)
        else proof.close()
    }

    @Synchronized
    fun outcome(results: List<StepResult>, paymentOrigin: String? = null): Outcome {
        try {
            val rows = JSONArray()
            val audit = JSONArray()
            val active = !closed && work.active().asBoolean
            var status: String? = null
            var safety = false
            var payment: JSONObject? = null
            results.forEachIndexed { index, result ->
                val row = JSONObject().put("step_index", index)
                val step = steps.getOrNull(index) ?: return Outcome.refused("offline")
                when (result.outcome) {
                    StepOutcome.APPLIED -> {
                        if (step is DriveStep.SecureFill) return Outcome.refused("offline")
                        row.put("outcome", "applied")
                    }
                    StepOutcome.FILLED -> {
                        val traced = filled[index]
                        if (!active || step !is DriveStep.SecureFill || traced == null) return Outcome.refused("offline")
                        row.put("outcome", "filled")
                        appendAudit(audit, index, traced)
                        safety = true
                    }
                    StepOutcome.DECLINED, StepOutcome.EXPIRED -> {
                        if (active && step is DriveStep.SecureFill && index == results.lastIndex) {
                            row.put("outcome", result.outcome.wireName)
                            status = "refused"
                            safety = true
                        } else {
                            val code = if (result.outcome == StepOutcome.EXPIRED) "expired" else "denied"
                            row.put("outcome", "refused").put("code", code)
                        }
                    }
                    StepOutcome.BLOCKED -> row.put("outcome", "refused").put("code", "denied")
                    StepOutcome.FAILED -> row.put("outcome", "refused").put("code", "offline")
                    StepOutcome.PAUSED, StepOutcome.YOUR_TURN -> {
                        status = if (result.outcome == StepOutcome.YOUR_TURN) "handed_over" else "paused"
                        if (work.command().protocol() != 3 && result.outcome == StepOutcome.YOUR_TURN && index == results.lastIndex &&
                            paymentOrigin != null && Origin.parse(paymentOrigin) != null) {
                            row.put("outcome", "your_turn_payment")
                            payment = JSONObject().put("step_index", index).put("origin", paymentOrigin)
                            safety = true
                        } else row.put("outcome", "paused").put("reason", "owner_required")
                    }
                }
                if (work.command().protocol() == 3 && !safety) {
                    val changed = result.changed
                    row.put("changed", JSONObject().put("url", changed.url)
                        .put("title", changed.title).put("content", changed.content))
                        .put("settled", result.settled)
                    if (result.outcome != StepOutcome.APPLIED && result.code != null) row.put("code", result.code)
                    if (row.opt("outcome") == "refused") status = "refused"
                    if (row.opt("outcome") == "paused") {
                        status = "paused"
                        row.remove("reason")
                        if (row.opt("code") != "human_check") row.put("code", "owner_required")
                    }
                }
                rows.put(row)
            }
            if (audit.length() > 0 && !work.active().asBoolean) return Outcome.refused("offline")
            val terminal = status ?: if (results.size < steps.size) "paused" else "done"
            if (safety) {
                val payload = JSONObject().put("kind", "steps").put("results", rows)
                payment?.let { payload.put("payment", it) }
                val outcome = if (terminal == "handed_over" && payment == null) "paused" else terminal
                if (audit.length() > 0) return Outcome.auditedFill(work, outcome, payload.put("audit", audit))
                return Outcome(outcome, payload)
            }
            if (work.command().protocol() == 3) {
                return Outcome(terminal, JSONObject().put("kind", "steps").put("results", rows))
            }
            if (terminal == "done") {
                return Outcome.done(JSONObject().put("kind", "steps").put("results", rows))
            }
            return Outcome(terminal, JSONObject().put("reason", "owner_required").put("results", rows))
        } finally {
            close()
        }
    }

    private fun appendAudit(audit: JSONArray, index: Int, fill: Filled) {
        val frame = fill.proof.frame
        val performed = Instant.ofEpochMilli(fill.performedAtMillis).toString()
        fun marker(event: String) = JSONObject().put("step_index", index).put("event", event)
            .put("origin", frame.origin.value).put("performed_at", performed)
        audit.put(marker("approved_with_passkey").put("approval", fill.proof.approvalJson()))
        audit.put(marker(if (frame.kind == FillKind.CODE) "code_filled" else "password_filled"))
    }

    @Synchronized
    override fun close() {
        closed = true
        pending?.close()
        pending = null
        filled.values.forEach { it.proof.close() }
        filled.clear()
    }
}
