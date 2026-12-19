package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.io.File
import org.json.JSONObject

internal fun coreVectors() =
    JSONObject(File("app/browser/session/test/resources/workflow/os-l69-android-vectors.json").readText())

object A42VectorTest {
    @JvmStatic fun main(args: Array<String>) {
        val vectors = coreVectors()
        check(vectors.text("format") == "lemma.workflow.replay.v1")
        var events = 0
        var replayed = 0
        for (scenario in vectors.rows("vectors")) {
            val name = scenario.text("name")
            val program = WorkflowProgram(vectors.getJSONObject("programs").getJSONObject(scenario.text("program")).toString())
            val engine = WorkflowInterpreter(program)
            val history = scenario.rows("history")
            val start = engine.start(scenario.text("run_id"), scenario.getJSONObject("inputs"), vectors.number("start_ms"))
            val checkpoints = mutableListOf(start.wire.toString())
            for (offset in history.indices) {
                var cp = Cursor(JSONObject(checkpoints[offset]))
                for (index in offset until history.size) {
                    val row = history[index]
                    val previous = cp.wire.toString()
                    val change = engine.transition(cp, row.getJSONObject("event"), row.number("at_ms"))
                    check(cp.wire.toString() == previous) { "Mutated prior checkpoint" }
                    cp = change.cursor
                    val expect = row.getJSONObject("expect")
                    for (field in listOf("pc", "status", "version", "epoch", "reason")) {
                        check(cp.wire.value(field)?.toString() == expect.value(field)?.toString()) {
                            "$name event $index from $offset $field got ${cp.wire.value(field)} expected ${expect.value(field)}"
                        }
                    }
                    val requests = expect.getJSONArray("requests")
                    check(change.intents.map { it.text("result_id") } == List(requests.length(), requests::getString))
                    if (offset == 0) {
                        checkpoints.add(cp.wire.toString())
                        events++
                    } else {
                        check(cp.wire.toString() == checkpoints[index + 1]) { "$name suffix differs at $index" }
                        replayed++
                    }
                }
            }
        }
        check(events == 47)
        val waiting = WorkflowProgram(vectors.getJSONObject("programs").getJSONObject("waiting").toString())
        val machine = WorkflowInterpreter(waiting)
        var cursor = machine.start("reload", JSONObject(), 100)
        repeat(2) { cursor = machine.transition(cursor, cursor.stamp.event("tick"), 101).cursor }
        val restored = Cursor(JSONObject(cursor.wire.toString()))
        val signal = restored.stamp.event("signal").put("signal", "page_ready").put("alias", "selected_tab")
        for (bad in listOf<Any>(JSONObject.NULL, "1", true, 2L, 1.5)) {
            check(machine.transition(restored, signal.put("source_version", bad), 102).cursor === restored)
        }
        check(machine.transition(restored, signal.put("source_version", 1L), 102).cursor.reason == "signal")
        println("A42 restored source version matched a native Long and rejected five invalid versions")
        println("A42 core vectors: 6 histories, $events events and $replayed replay transitions passed")
    }
}
