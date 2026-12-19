package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.number(field: String): Long {
    val n = get(field) as Number
    return n.toLong().also { require(it in 0..9_007_199_254_740_991L && it.toDouble() == n.toDouble()) }
}

internal fun JSONObject.text(field: String) = (get(field) as String).also { require(it.isNotEmpty()) }
internal fun JSONObject.rows(field: String) = getJSONArray(field).let { a -> List(a.length(), a::getJSONObject) }
internal fun JSONObject.copyObject() = JSONObject(toString())
internal fun JSONObject.value(field: String): Any? = opt(field)?.takeUnless { it === JSONObject.NULL }
internal fun jsonArray(values: Iterable<Any>) = JSONArray().apply { values.forEach { put(it) } }
internal fun fingerprint(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal val opaqueId = Regex("[a-zA-Z0-9._:-]{1,128}")
internal val counters = listOf("steps", "loop_passes", "agent_calls", "read_retries", "reads",
    "captures", "approvals", "writes", "notifications")
internal val terminal = setOf("done", "failed", "stopped", "expired")
internal val effectKinds = setOf("stage", "write", "notify")

/** Core admits and compiles plans. Bind the exact authenticated bytes, never a draft from a page. */
internal class WorkflowProgram(compiled: String) {
    val digest = fingerprint(compiled.toByteArray())
    val header = JSONObject(compiled)
    val id = header.text("plan_id")
    val revision = header.number("revision")
    val ops = header.rows("instructions")
    val budgets = header.getJSONObject("budgets")
    val resources = header.rows("resources").associateBy { it.text("alias") }

    init {
        require(compiled.length <= 1_048_576 && id.matches(opaqueId) && revision > 0)
        require(header.number("protocol_version") == 3L && header.number("plan_version") == 1L &&
            header.number("instruction_version") == 1L)
        require(ops.size in 1..1_000 && ops.first().text("kind") == "start")
        require(resources.size == header.getJSONArray("resources").length())
        require(budgets.number("deadline_ms") in 1..Int.MAX_VALUE.toLong())
        counters.forEach { require(budgets.number(it) <= Int.MAX_VALUE) }
        val allowed = header.getJSONArray("permitted_operations").let { a ->
            List(a.length()) { a.get(it) as String }.toSet()
        }
        val seen = mutableSetOf<String>()
        val effects = mapOf("start" to "none", "end" to "none", "repeat" to "none", "branch" to "none",
            "wait" to "wait", "transform" to "none", "parallel" to "consult", "consult" to "consult",
            "stage" to "stage", "request_approval" to "approval", "write" to "write", "notify" to "notify")
        ops.forEachIndexed { i, op ->
            val kind = op.text("kind")
            val name = op.text("node_id")
            require(name.matches(opaqueId) && seen.add(name))
            require(if (kind == "observe") op.text("effect") in setOf("read", "capture")
                else op.text("effect") == effects[kind])
            if (op.text("effect") !in setOf("none", "wait")) require(op.text("effect") in allowed)
            if (op.has("alias")) require(resources.containsKey(op.text("alias")))
            for (field in listOf("next", "body_pc", "then_pc", "else_pc")) {
                if (op.value(field) != null) require(op.number(field) < ops.size)
            }
            if (kind == "end") require(op.value("next") == null)
            if (kind == "repeat") require(op.number("body_pc") > i && op.number("max_passes") > 0)
            if (kind == "stage" || kind == "write") {
                val resource = resources.getValue(op.text("alias"))
                require(resource.text("kind") in setOf("file", "workspace"))
                require(op.number("expected_version") == resource.number("version"))
            }
            if (kind == "write") {
                val stage = ops.take(i).single { it.text("node_id") == op.text("staged_by") }
                val decision = ops.take(i).single { it.text("node_id") == op.text("approved_by") }
                require(stage.text("kind") == "stage" && stage.text("alias") == op.text("alias") &&
                    stage.number("expected_version") == op.number("expected_version") &&
                    decision.text("kind") == "request_approval" && decision.text("staged_by") == stage.text("node_id"))
            }
        }
    }
}

internal data class RunStamp(val run: String, val revision: Long, val epoch: Long, val version: Long) {
    fun event(kind: String) = JSONObject().put("kind", kind).put("run_id", run).put("revision", revision)
        .put("epoch", epoch).put("version", version)

    companion object {
        fun read(wire: JSONObject) = RunStamp(wire.text("run_id"), wire.number("revision"),
            wire.number("epoch"), wire.number("version"))
    }
}

internal class Cursor(val wire: JSONObject) {
    val stamp get() = RunStamp.read(wire)
    val status get() = wire.text("status")
    val reason get() = wire.text("reason")
    val pc get() = wire.value("pc")?.let { wire.number("pc").toInt() }
    val pending get() = wire.rows("pending")
    val frames get() = wire.rows("frames")
    val now get() = wire.number("at_ms")
    val deadline get() = wire.number("deadline_ms")
    val unresolved get() = pending.any { it.text("operation") in effectKinds }
    fun state(status: String, reason: String) {
        wire.put("status", status).put("reason", reason)
    }
    fun policy(policy: String, reason: String) {
        state(if (policy == "pause") "paused" else "failed", reason)
        wire.remove("paused_from")
    }
    fun advance(next: Any?) {
        wire.put("pc", next ?: JSONObject.NULL).put("pending", JSONArray())
        wire.remove("paused_from")
        wire.remove("wait")
        state("running", "next")
    }
    fun key(node: String, ordinal: Int): String = JSONArray().put(stamp.run).put(node)
        .put(jsonArray(frames.map { it.number("pass") })).put(ordinal).toString()

    fun spend(program: WorkflowProgram, counter: String, count: Int = 1): Boolean {
        val spent = wire.getJSONObject("spent")
        val next = spent.number(counter) + count
        if (next > program.budgets.number(counter)) {
            policy("fail", "budget_$counter")
            return false
        }
        spent.put(counter, next)
        return true
    }

    fun lookup(source: JSONObject): Any? = when (source.text("kind")) {
        "iteration" -> frames.firstOrNull { it.text("node_id") == source.text("node_id") }?.number("pass")
        "input" -> wire.getJSONObject("inputs").value(source.text("port"))
        "output" -> wire.getJSONObject("values").optJSONObject(source.text("node_id"))?.value(source.text("port"))
        else -> null
    }

    fun bind(fields: List<JSONObject>): JSONObject? {
        val values = JSONObject()
        for (field in fields) values.put(field.text("name"), lookup(field.getJSONObject("source")) ?: return null)
        return values
    }
}

internal fun sampleProblem(ports: List<JSONObject>, values: JSONObject): String? {
    for (port in ports) {
        val name = port.text("name")
        if (!values.has(name)) return "missing"
        val value = values.value(name) ?: continue
        val valid = when (port.text("value_type")) {
            "number" -> value is Number && value.toDouble().isFinite()
            "boolean" -> value is Boolean
            "text" -> value is String
            else -> value is String && value.isNotEmpty()
        }
        if (!valid) return "invalid"
    }
    return if (values.length() == ports.size) null else "invalid"
}

internal data class Transition(val cursor: Cursor, val intents: List<JSONObject> = emptyList())
