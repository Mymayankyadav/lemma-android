package io.github.mymayankyadav.lemma.browser.drive.workflow

import org.json.JSONArray
import org.json.JSONObject

internal fun issue(program: WorkflowProgram, cp: Cursor, op: JSONObject): List<JSONObject> {
    val intents = mutableListOf<JSONObject>()
    val deadline = minOf(cp.deadline, cp.frames.minOfOrNull { it.number("deadline_ms") } ?: cp.deadline)
    val until = if (op.has("timeout_ms")) minOf(deadline, cp.now + op.number("timeout_ms")) else deadline
    val node = op.text("node_id")
    val kind = op.text("kind")
    fun receipt(name: String) = cp.wire.getJSONObject("receipts").value(cp.key(op.text(name), 0))
    fun add(inputs: JSONObject?, expected: JSONArray, id: String = node, expiry: Long = until) {
        if (inputs == null || inputs.keys().asSequence().any { inputs.isNull(it) }) {
            cp.policy(program.header.text("on_missing"), "missing_input")
            return
        }
        val stamp = cp.stamp
        val ordinal = intents.size
        intents.add(JSONObject().put("run_id", stamp.run).put("revision", stamp.revision).put("epoch", stamp.epoch)
            .put("node_id", node).put("ordinal", ordinal).put("loop_path", jsonArray(cp.frames.map { it.number("pass") }))
            .put("operation", kind).put("key", cp.key(node, ordinal)).put("attempt", 0)
            .put("result_id", id).put("inputs", inputs).put("expected", expected).put("deadline_ms", expiry))
    }
    when (kind) {
        "observe" -> if (cp.spend(program, if (op.text("effect") == "capture") "captures" else "reads")) {
            add(JSONObject(), op.getJSONArray("outputs"))
        }
        "transform" -> add(cp.bind(op.rows("inputs")), JSONArray().put(op.getJSONObject("output")))
        "consult" -> if (cp.spend(program, "agent_calls")) add(cp.bind(op.rows("inputs")), op.getJSONArray("outputs"))
        "parallel" -> {
            val jobs = op.rows("assignments")
            require(jobs.isNotEmpty() && jobs.all { it.text("mode") == "read_only" })
            if (cp.spend(program, "agent_calls", jobs.size)) for (job in jobs) {
                add(cp.bind(job.rows("inputs")), JSONArray().put(job.getJSONObject("output")),
                    job.text("assignment_id"), minOf(until, cp.now + job.number("timeout_ms")))
            }
        }
        "stage" -> add(JSONObject().put("document", cp.lookup(op.getJSONObject("document")) ?: JSONObject.NULL), JSONArray())
        "request_approval" -> if (cp.spend(program, "approvals")) {
            add(JSONObject().put("stage", receipt("staged_by") ?: JSONObject.NULL), JSONArray())
        }
        "write" -> if (cp.spend(program, "writes")) {
            add(JSONObject().put("stage", receipt("staged_by") ?: JSONObject.NULL)
                .put("decision", receipt("approved_by") ?: JSONObject.NULL), JSONArray())
        }
        "notify" -> if (cp.spend(program, "notifications")) {
            add(JSONObject().put("message", cp.lookup(op.getJSONObject("message")) ?: JSONObject.NULL), JSONArray())
        }
        else -> error("Not an operation")
    }
    if (cp.status != "running") return emptyList()
    cp.wire.put("pending", jsonArray(intents))
    cp.state(if (kind == "request_approval") "needs_owner" else "pending", kind)
    return intents
}

internal fun receive(
    program: WorkflowProgram, cp: Cursor, op: JSONObject, ticket: JSONObject, event: JSONObject,
): List<JSONObject> {
    val kind = op.text("kind")
    val key = ticket.text("key")
    if (event.text("kind") == "success") {
        if (kind == "request_approval" && event.value("approved") != true) {
            cp.policy(op.text("on_denied"), "denied")
            return emptyList()
        }
        if (cp.unresolved || kind == "request_approval") {
            val receipt = event.value("receipt") as? String
            if (receipt.isNullOrBlank()) {
                cp.state("needs_reconciliation", "missing_receipt")
                return emptyList()
            }
            cp.wire.getJSONObject("receipts").put(key, receipt)
        }
        val values = event.optJSONObject("values")
        val problem = if (values == null) "invalid" else sampleProblem(ticket.rows("expected"), values)
        if (problem != null) {
            cp.policy(program.header.text(if (problem == "missing") "on_missing" else "on_failure"), "${problem}_result")
            return emptyList()
        }
        cp.wire.getJSONObject("values").put(ticket.text("result_id"), checkNotNull(values).copyObject())
        cp.wire.put("pending", jsonArray(cp.pending.filterNot { it.text("key") == key }))
        if (cp.pending.isEmpty()) cp.advance(op.value("next"))
        return emptyList()
    }
    if (event.text("kind") == "uncertain" || cp.unresolved) {
        cp.state("needs_reconciliation", "unconfirmed")
        return emptyList()
    }
    if (event.value("retryable") == true && kind == "observe" && op.text("effect") == "read" &&
        ticket.number("attempt") < op.number("retries")) {
        if (!cp.spend(program, "read_retries") || !cp.spend(program, "steps") || !cp.spend(program, "reads")) return emptyList()
        val next = ticket.copyObject().put("attempt", ticket.number("attempt") + 1)
        cp.wire.put("pending", JSONArray().put(next))
        cp.state("pending", "retry")
        return listOf(next)
    }
    cp.policy(program.header.text("on_failure"), "operation_failed")
    return emptyList()
}
