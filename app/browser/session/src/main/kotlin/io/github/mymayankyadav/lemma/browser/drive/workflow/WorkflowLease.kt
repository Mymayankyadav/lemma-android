package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Bound to a single authenticated Drive participant. The server owns claim and advance transactions. */
internal interface WorkflowAuthority {
    fun claim(run: String, epoch: Long): JSONObject?
    fun advance(batch: JSONObject): JSONObject?
    fun stop(run: String, epoch: Long): Boolean
    /** Only a verified, already selected initial lease can be withdrawn before its first disk write. */
    fun withdrawInitial(run: String): Boolean = false
    /** The first-party owner endpoint supplies only a contiguous, checkpoint-preserving control history. */
    fun controlReceipt(run: String, fromVersion: Long): JSONObject? = null
}

internal data class WorkflowBinding(
    val owner: String, val device: String, val task: String, val session: String, val bindingId: String,
    val generation: Long, val tab: String, val profile: String, val tabVersion: Long, val expiresAt: Long,
    val inputRef: String, val inputDigest: String,
) {
    init {
        require(listOf(owner, device, task, session, tab).all { it.matches(opaqueId) })
        require(listOf(bindingId, inputRef).all { it.matches(Regex("[A-Za-z0-9_-]{8,96}")) })
        require(inputDigest.matches(Regex("[a-f0-9]{64}")))
        require(generation > 0 && tabVersion > 0 && profile in setOf("personal", "private") && expiresAt > 0)
    }

    fun pin(): String = fingerprint(jsonArray(listOf(owner, device, task, session, bindingId, generation,
        tab, profile, tabVersion, expiresAt, inputRef, inputDigest)).toString().toByteArray())
}

internal data class Lease(
    val id: String, val stamp: RunStamp, val until: Long, val deadline: Long, val pending: List<JSONObject>,
    val checkpoint: JSONObject,
) {
    companion object {
        fun verify(reply: JSONObject, program: WorkflowProgram, cp: Cursor, binding: WorkflowBinding, now: Long): Lease? =
            verify(reply, program, cp.stamp, binding, now) { cp.matchesCheckpoint(it, program, binding) }

        fun renew(
            reply: JSONObject, program: WorkflowProgram, previous: RunStamp,
            binding: WorkflowBinding, now: Long, expected: JSONObject,
        ): Lease? = verify(reply, program, previous, binding, now) { current ->
            listOf("state", "node_id", "value_ref").all { current.text(it) == expected.text(it) } &&
                current.number("steps") == expected.number("steps") &&
                current.getJSONArray("loop_path").toString() == expected.getJSONArray("loop_path").toString()
        }?.takeIf { it.pending.isEmpty() }

        private fun verify(
            reply: JSONObject, program: WorkflowProgram, stamp: RunStamp, binding: WorkflowBinding,
            now: Long, matches: (JSONObject) -> Boolean,
        ): Lease? = runCatching {
            val lease = reply.text("lease_id")
            val until = Instant.parse(reply.text("lease_until")).toEpochMilli()
            val end = Instant.parse(reply.text("deadline")).toEpochMilli()
            require(UUID.fromString(lease).toString() == lease && reply.text("binding_id") == binding.bindingId)
            require(reply.text("plan_id") == program.id && RunStamp.read(reply) == stamp)
            require(now < until && until <= now + 60_000 && until <= minOf(binding.expiresAt, end))
            val checkpoint = reply.getJSONObject("checkpoint")
            require(matches(checkpoint))
            val pending = reply.rows("pending")
            pending.forEach { row ->
                for (key in listOf("delivery_id", "assignment_id")) {
                    require(UUID.fromString(row.text(key)).toString() == row.text(key))
                }
                require(row.number("attempt") <= 2 && row.number("ordinal") <= 3)
                require(Instant.parse(row.text("expires_at")).toEpochMilli() > now)
            }
            require(pending.size <= 4 && pending.distinctBy { it.text("delivery_id") }.size == pending.size)
            Lease(lease, stamp, until, end, pending, checkpoint.copyObject())
        }.getOrNull()
    }
}

internal fun inputRef(ticket: JSONObject): String =
    if (ticket.text("operation") == "request_approval") ticket.text("approval_ref")
    else fingerprint(ticket.text("key").toByteArray())

internal fun action(op: JSONObject) = if (op.text("kind") == "transform") "transform" else op.text("effect")

/** OS-L70 accepts opaque references only. No inputs, results, origins or approval material leave the journal. */
internal fun batch(
    program: WorkflowProgram, previous: Cursor, step: Transition, binding: WorkflowBinding,
    lease: Lease, delivery: String?, resultRef: String?,
): JSONObject {
    val cp = step.cursor
    val event = UUID.randomUUID().toString()
    val node = program.ops[cp.pc ?: checkNotNull(previous.pc)]
    val checkpoint = JSONObject().put("state", cp.status).put("node_id", node.text("node_id"))
        .put("loop_path", jsonArray(cp.frames.map { it.number("pass") }))
        .put("steps", cp.wire.getJSONObject("spent").number("steps")).put("value_ref", event)
    val requests = step.intents.map { ticket ->
        val op = program.ops[checkNotNull(cp.pc)]
        val ttl = minOf(ticket.number("deadline_ms"), binding.expiresAt, lease.deadline) - cp.now
        require(ttl in 1..Int.MAX_VALUE.toLong())
        JSONObject().put("node_id", ticket.text("node_id")).put("loop_path", ticket.getJSONArray("loop_path"))
            .put("ordinal", ticket.number("ordinal")).put("attempt", ticket.number("attempt"))
            .put("operation", action(op)).put("input_ref", inputRef(ticket)).put("delay_ms", 0).put("ttl_ms", ttl)
    }
    val receipts = JSONArray()
    if (delivery != null && resultRef != null) {
        require(resultRef.matches(Regex("[A-Za-z0-9_-]{8,96}")))
        receipts.put(JSONObject().put("delivery_id", delivery).put("result_ref", resultRef))
    }
    return JSONObject().put("protocol_version", 3).put("run_id", cp.stamp.run).put("binding_id", binding.bindingId)
        .put("revision", cp.stamp.revision).put("epoch", cp.stamp.epoch).put("expected_version", previous.stamp.version)
        .put("lease_id", lease.id).put("event_id", event).put("checkpoint", checkpoint)
        .put("requests", jsonArray(requests)).put("receipts", receipts)
}
