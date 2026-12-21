package io.github.mymayankyadav.lemma.browser.drive.workflow

import org.json.JSONArray
import org.json.JSONObject

/** Instruction version 1. One stamped event produces a new cursor and zero or more undispatched intents. */
internal class WorkflowInterpreter(val program: WorkflowProgram) {
    private val header = program.header

    fun start(run: String, inputs: JSONObject, now: Long, epoch: Long = 0): Cursor {
        require(run.matches(opaqueId) && epoch >= 0 && now in 0..9_007_197_107_257_344L)
        val wire = RunStamp(run, program.revision, epoch, 0).event("tick")
        wire.remove("kind")
        wire.put("plan_id", program.id).put("pc", 0).put("at_ms", now)
            .put("deadline_ms", now + program.budgets.number("deadline_ms"))
            .put("inputs", inputs.copyObject()).put("pending", JSONArray()).put("frames", JSONArray())
            .put("values", JSONObject()).put("choices", JSONObject()).put("outputs", JSONObject())
            .put("receipts", JSONObject()).put("spent", JSONObject().apply { counters.forEach { put(it, 0) } })
        val cp = Cursor(wire)
        cp.state("running", "start")
        sampleProblem(header.rows("input_schema"), inputs)?.let {
            wire.put("inputs", JSONObject())
            cp.policy(header.text(if (it == "missing") "on_missing" else "on_failure"), "${it}_input")
        }
        return cp
    }

    fun transition(previous: Cursor, event: JSONObject, time: Long): Transition {
        val old = previous.stamp
        require(previous.wire.text("plan_id") == program.id && old.revision == program.revision)
        val unchanged = Transition(previous)
        if (previous.status in terminal) return unchanged
        val stamp = RunStamp.read(event)
        if (stamp.copy(version = old.version) != old) return unchanged
        val cp = Cursor(previous.wire.copyObject())
        val op = program.ops[checkNotNull(cp.pc)]
        val kind = event.text("kind")
        cp.wire.put("version", old.version + 1).put("at_ms", maxOf(previous.now, time))
        val changed = Transition(cp)
        if (kind == "stop") {
            cp.state("stopped", "owner_stop")
            cp.wire.put("epoch", old.epoch + 1)
            return changed
        }
        if (cp.now >= cp.deadline) {
            cp.state("expired", "deadline")
            return changed
        }
        if (stamp.version != old.version) return unchanged
        if (timeout(cp, op)) return changed
        if (kind == "pause" && cp.status != "paused" && cp.status != "needs_reconciliation") {
            cp.policy("pause", "owner_pause")
            cp.wire.put("paused_from", previous.status)
            return changed
        }
        if (cp.status == "paused") {
            if (kind != "resume" || !cp.wire.has("paused_from")) return unchanged
            cp.state(cp.wire.text("paused_from"), "resumed")
            cp.wire.remove("paused_from")
            timeout(cp, op)
            return changed
        }
        if (cp.status == "waiting") {
            val wait = cp.wire.getJSONObject("wait")
            if (kind != "signal" || wait.text("signal") == "time" ||
                wait.text("signal") != event.value("signal") || wait.value("alias") != event.value("alias") ||
                !sameSourceVersion(wait, event)) return unchanged
            cp.advance(op.value("next"))
            cp.state("running", "signal")
            return changed
        }
        if (kind in setOf("success", "failure", "uncertain")) {
            if (cp.status == "needs_reconciliation" && kind != "success") return unchanged
            val ticket = cp.pending.firstOrNull {
                it.text("key") == event.value("key") && it.number("attempt") == event.number("attempt")
            } ?: return unchanged
            return Transition(cp, receive(program, cp, op, ticket, event))
        }
        if (cp.status != "running" || kind != "tick") return unchanged
        if (!cp.spend(program, "steps")) return changed
        when (op.text("kind")) {
            "start" -> cp.advance(op.value("next"))
            "branch" -> decide(cp, op, op.getJSONObject("predicate"))?.let {
                cp.advance(op.number(if (it) "then_pc" else "else_pc"))
            }
            "repeat" -> repeat(cp, op)
            "wait" -> {
                val signal = op.text("signal")
                val wait = JSONObject().put("signal", signal).put("until_ms", cp.now + op.number("timeout_ms"))
                program.resources[op.value("alias")]?.let {
                    wait.put("alias", it.text("alias")).put("source_version", it.number("version"))
                }
                cp.wire.put("wait", wait)
                cp.state("waiting", signal)
            }
            "end" -> {
                val output = cp.bind(op.rows("outputs"))
                if (output == null) cp.policy(header.text("on_missing"), "missing_output")
                else {
                    cp.wire.put("outputs", output).put("frames", JSONArray()).put("pc", JSONObject.NULL)
                    cp.state("done", "end")
                }
            }
            else -> return Transition(cp, issue(program, cp, op))
        }
        return changed
    }

    private fun sameSourceVersion(wait: JSONObject, event: JSONObject): Boolean {
        // Android and JVM JSON may narrow a saved Long to an Int when reading the checkpoint.
        if (wait.value("source_version") == null || event.value("source_version") == null)
            return wait.value("source_version") == null && event.value("source_version") == null
        return runCatching { wait.number("source_version") == event.number("source_version") }.getOrDefault(false)
    }

    private fun decide(cp: Cursor, op: JSONObject, test: JSONObject, left: JSONObject? = null): Boolean? {
        val a = cp.lookup(left ?: test.getJSONObject("left"))
        val b = test.optJSONObject("right")?.let(cp::lookup)
        val choice = if (a == null || test.has("right") && b == null) {
            if (test.text("on_unknown") != "otherwise") {
                cp.policy(test.text("on_unknown"), "unknown_predicate")
                return null
            }
            false
        } else {
            val equal = if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b
            when (test.text("compare")) {
                "is_true" -> a == true
                "is_false" -> a == false
                "eq" -> equal
                "ne" -> !equal
                "lt" -> (a as Number).toDouble() < (b as Number).toDouble()
                "le" -> (a as Number).toDouble() <= (b as Number).toDouble()
                "gt" -> (a as Number).toDouble() > (b as Number).toDouble()
                "ge" -> (a as Number).toDouble() >= (b as Number).toDouble()
                else -> error("Invalid predicate")
            }
        }
        cp.wire.getJSONObject("choices").put(op.text("node_id"), choice)
        return choice
    }

    private fun repeat(cp: Cursor, op: JSONObject) {
        val frames = cp.frames.toMutableList()
        val prior = frames.lastOrNull()?.takeIf { it.number("pc").toInt() == cp.pc }
        val pass = if (prior != null) prior.number("pass") + 1 else 0L
        val rule = op.getJSONObject("rule")
        val enter = if (rule.text("kind") == "fixed") pass < rule.number("count")
            else decide(cp, op, rule.getJSONObject("predicate"),
                if (prior != null) rule.optJSONObject("next_left") else null) ?: return
        if (prior != null) frames.removeAt(frames.lastIndex)
        if (!enter) {
            cp.wire.put("frames", jsonArray(frames))
            cp.advance(op.value("next"))
            return
        }
        if (pass >= op.number("max_passes")) return limit(cp, op, frames.size)
        if (!cp.spend(program, "loop_passes")) return
        val start = if (prior != null) maxOf(cp.now, prior.number("started_ms") + op.number("interval_ms")) else cp.now
        val end = prior?.number("deadline_ms") ?: (cp.now + op.number("deadline_ms"))
        frames.add(JSONObject().put("pc", cp.pc).put("node_id", op.text("node_id")).put("pass", pass)
            .put("started_ms", start).put("deadline_ms", end))
        cp.wire.put("frames", jsonArray(frames))
        cp.advance(op.number("body_pc"))
        if (start > cp.now) {
            cp.wire.put("wait", JSONObject().put("signal", "interval").put("until_ms", minOf(start, end)))
            cp.state("waiting", "interval")
        }
    }

    private fun limit(cp: Cursor, op: JSONObject, index: Int) {
        if (cp.unresolved) cp.state("needs_reconciliation", "unconfirmed")
        else if (op.text("on_limit") == "continue") {
            cp.wire.put("frames", jsonArray(cp.frames.take(index)))
            cp.advance(op.value("next"))
            cp.state("running", "repeat_limit")
        } else cp.policy(op.text("on_limit"), "repeat_limit")
    }

    private fun timeout(cp: Cursor, op: JSONObject): Boolean {
        if (cp.status == "paused" || cp.status == "needs_reconciliation") return false
        val index = cp.frames.indexOfFirst { it.number("deadline_ms") <= cp.now }
        if (index >= 0) {
            limit(cp, program.ops[cp.frames[index].number("pc").toInt()], index)
            return true
        }
        val wait = cp.wire.optJSONObject("wait")
        if (wait != null && cp.now >= wait.number("until_ms")) {
            if (wait.text("signal") == "interval") cp.advance(cp.pc)
            else if (op.text("on_timeout") == "continue") {
                cp.advance(op.value("next"))
                cp.state("running", "wait_timeout")
            } else cp.policy(op.text("on_timeout"), "wait_timeout")
            return true
        }
        if (op.has("on_timeout") && cp.pending.any { it.number("deadline_ms") <= cp.now }) {
            cp.policy(op.text("on_timeout"), "operation_timeout")
            return true
        }
        return false
    }
}
