package io.github.mymayankyadav.lemma.browser.drive.workflow

import io.github.mymayankyadav.lemma.browser.drive.NativeWorkflowSession
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import javax.crypto.KeyGenerator
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic signed endpoint boundary. Discovery, executor, lease checks and encrypted disk are production code. */
internal class NativeHarness(val pageReady: Boolean = false) : WorkflowDevicePort, WorkflowDrive, AutoCloseable {
    fun id() = UUID.randomUUID().toString()
    val seat = WorkflowSeat(id(), id(), "task_test01", id(), 2, "tab-fixture", "personal", 1)
    val run = id()
    var now = 1_000L
    var version = 0L
    var paused = false
    var present = true
    var lost = false
    var reports = mutableListOf<String>()
    var timers = mutableListOf<Runnable>()
    var controls = JSONArray()
    val operations = mutableListOf<String>()
    val direct = Executor { it.run() }
    val root = Files.createTempDirectory("a42-native")
    val secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    val journal = WorkflowJournal(root, seat.owner, seat.device, run) { secret }
    val inputs = JSONObject().put("title", "private synthetic input")
    val program = coreVectors().getJSONObject("programs").getJSONObject("waiting").apply {
        put("input_schema", JSONArray("""[{"name":"title","value_type":"text","unit":"none"}]"""))
        if (!pageReady) rows("instructions")[1].apply { put("signal", "time"); remove("alias") }
        rows("instructions")[2].put("outputs", JSONArray("""[{"name":"title","source":{"kind":"input","port":"title"}}]"""))
    }
    val pending = mutableListOf<JSONObject>()
    val receipts = mutableListOf<String>()
    val actions = mutableListOf<String>()
    var claimId = ""
    var denied = false
    var admitted = false
    var workspace = false
    var corrupt = false
    val stage = JSONObject("""{"stage_ref":"saved_stage","alias":"workspace","expected_version":1,
        "request_ref":"save_request","revision":2,"digest":"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"}""")
    fun prepareWrite() {
        workspace = true
        val nested = coreVectors().getJSONObject("programs").getJSONObject("nested")
        val rows = nested.rows("instructions")
        val instructions = listOf(0, 8, 9, 10, 12).mapIndexed { index, row ->
            rows[row].copyObject().apply { if (index < 4) put("next", index + 1) }
        }
        inputs.put("title", "candidate_v2")
        instructions[1].put("document", JSONObject("""{"kind":"input","port":"title"}"""))
        instructions[4].put("outputs", JSONArray())
        program.put("instructions", jsonArray(instructions)).put("resources", nested.getJSONArray("resources"))
            .put("permitted_operations", nested.getJSONArray("permitted_operations"))
            .put("input_schema", JSONArray("""[{"name":"title","value_type":"document","unit":"none"}]"""))
    }
    var checkpoint = JSONObject("""{"node_id":"start","state":"running","loop_path":[],"steps":0,"value_ref":"original_inputs"}""")
    lateinit var device: WorkflowDeviceSession
    lateinit var runtime: NativeWorkflowSession
    lateinit var runner: WorkflowRunner
    val discovery = WorkflowDiscovery(seat, this, { p -> present && (p == null || p == "main_actor") }, { now })
    var mutate: (JSONObject) -> Unit = {}
    var active = ""
    var fallback = false
    var offline = false
    var stops: WorkflowStops? = null
    private fun choice() = RunStamp(run, 1, 0, version).event("run").put("plan_id", program.text("plan_id"))
        .put("state", if (paused) "paused" else checkpoint.text("state")).put("owner_paused", paused).put("can_resume", paused)
    private fun date(value: Long) = Instant.ofEpochMilli(value).toString()

    override fun signed(operation: String, args: JSONObject, current: () -> Boolean): JSONObject? {
        check(current() && seat.matches(args) && !args.toString().contains("private synthetic"))
        operations.add(operation)
        return when (operation) {
            "workflow_list" -> JSONObject().put("runs", JSONArray().put(choice()))
            "workflow_context" -> choice().apply {
                for (key in seat.arguments().keys()) put(key, seat.arguments().get(key))
                put("participant_ref", "main_actor").put("binding_id", "seat_binding")
                put("grant_expires", date(60_000)).put("deadline", date(60_000)).put("checkpoint", checkpoint)
                put("program", program.toString()).put("program_digest", fingerprint(program.toString().toByteArray()))
                put("input_ref", "original_inputs").put("versions", JSONObject().put("selected_tab", 1))
                put("capabilities", JSONArray().put("page_ready")).put("stages", JSONArray())
                if (workspace) {
                    put("versions", JSONObject().put("workspace", if (admitted) 2 else 1))
                    put("capabilities", if (admitted) JSONArray().put("reconcile") else
                        JSONArray().put("stage").put("request_approval").put("write"))
                    if (actions.isNotEmpty()) put("stages", JSONArray().put(stage.copyObject()))
                }
                mutate(this)
            }
            "workflow_claim" -> {
                check(!paused && args.text("binding_id") == "seat_binding" && args.text("run_id") == run)
                active = id()
                choice().put("checkpoint", checkpoint).put("inputs", if (version == 0L) inputs else JSONObject())
                    .put("binding_id", "seat_binding").put("lease_id", active).put("lease_until", date(now + 500))
                    .put("deadline", date(60_000)).put("pending", jsonArray(pending)).also { pending.clear() }
            }
            "workflow_advance" -> {
                val batch = args.getJSONObject("batch")
                check(batch.text("lease_id") == active && batch.number("expected_version") == version)
                checkpoint = batch.getJSONObject("checkpoint")
                val ids = JSONArray()
                for (request in batch.rows("requests")) {
                    check(batch.rows("receipts").isEmpty())
                    claimId = id()
                    ids.put(claimId)
                    pending.add(request.copyObject().put("delivery_id", claimId).put("assignment_id", id())
                        .put("expires_at", date(10_000)))
                }
                for (receipt in batch.rows("receipts")) {
                    check(receipt.text("delivery_id") == claimId)
                    receipts.add(receipt.text("result_ref"))
                }
                ++version
                if (lost) { present = false; return null }
                choice().put("event_id", batch.text("event_id")).put("deliveries", ids)
            }
            "workflow_effect", "workflow_reconcile" -> {
                check(workspace && args.text("lease_id") == active && args.text("delivery_id") == claimId)
                val node = checkpoint.text("node_id")
                val response = JSONObject().put("delivery_id", claimId)
                if (operation == "workflow_effect") {
                    check(node !in actions)
                    actions.add(node)
                    if (node == "preview") stage.copyObject().put("delivery_id", claimId).put("state", "classifying")
                    else response.put("state", "waiting")
                } else {
                    check(node in actions)
                    val result = stage.copyObject().put("delivery_id", claimId)
                    when (node) {
                        "preview" -> result.put("result_ref", "saved_stage")
                        "review" -> {
                            stage.put("decision_ref", "owner_decision")
                            if (corrupt) result.put("digest", "e".repeat(64))
                            result.put("decision_ref", "owner_decision").put("result_ref", "owner_decision")
                                .put("state", if (denied) "denied" else "approved")
                        }
                        "save" -> if (admitted) result.put("receipt_ref", "verified_receipt")
                            .put("result_ref", "candidate_v2") else response.put("state", "waiting")
                        else -> error(node)
                    }
                }
            }
            "workflow_control_receipt" -> choice().put("generation", 2).put("from_version", args.number("from_version"))
                .put("checkpoint", checkpoint).put("controls", controls)
            else -> error(operation)
        }
    }

    override fun ownerPause(run: String, epoch: Long, version: Long, paused: Boolean, current: () -> Boolean): Boolean {
        check(current() && run == this.run && epoch == 0L && version == this.version && paused != this.paused)
        this.paused = paused
        controls.put(JSONObject().put("kind", if (paused) "owner_pause" else "owner_resume")
            .put("version", ++this.version).put("epoch", 0))
        return true
    }

    override fun ownerStop(run: String, epoch: Long): Boolean {
        check(run == this.run && epoch == 0L)
        if (offline) return false
        fallback = true
        return true
    }

    override fun stopping(run: String) = stops?.waiting(run) == true

    fun select() = discovery.select(discovery.list().single(), journal::read)
    fun start(mount: Boolean = pageReady, beforeAttach: (NativeWorkflowSession) -> Unit = {}) {
        device = checkNotNull(select())
        runtime = NativeWorkflowSession(device, direct, direct, { _, task -> timers.add(task) },
            { now }, { reports.add(it) }, {}, { now })
        runner = WorkflowRunner(device.program, device.binding, journal, device, this, stops) { now }
        if (mount) runtime.observationPort(true)
        beforeAttach(runtime)
        runtime.attach(runner)
    }

    fun next() = timers.removeAt(0).run()
    override fun live() = runtime.capabilities()
    override fun cancel() = runtime.cancel(run)
    override fun observe(call: DriveDispatch) = runtime.deliver(call)
    override fun consult(call: DriveDispatch) = runtime.deliver(call)
    override fun transform(call: DriveDispatch) = runtime.deliver(call)
    override fun stage(call: DriveDispatch, alias: String, expectedVersion: Long) = runtime.deliver(call)
    override fun review(call: DriveDispatch) = runtime.deliver(call)
    override fun write(call: DriveDispatch, alias: String, expectedVersion: Long) = runtime.deliver(call)
    override fun notifyOwner(call: DriveDispatch) = runtime.deliver(call)
    override fun revision(stage: String, decision: String?) = runtime.revision(stage, decision)
    override fun close() { root.toFile().deleteRecursively() }
}

object A42NativeSessionTest {
    /** Exact OS-L70 signed-channel service response. The fixture clock is the capture time.
     * Re-encoding program via JSONObject would destroy the certified byte sequence. */
    private fun NativeHarness.coreHandoff() {
        val bytes = java.io.File("app/browser/session/test/A42-native-wire.json").readBytes()
        check(fingerprint(bytes) == "76a437e7ddf8fb416dfcf22e9150396e3dd28565b53b567b384b711ec0c79a80")
        val fixture = JSONObject(String(bytes, Charsets.UTF_8))
        val context = fixture.getJSONObject("context")
        val claim = fixture.getJSONObject("claim")
        val captured = fixture.number("now_ms")
        val scope = WorkflowSeat(fixture.text("owner"), fixture.text("device"), fixture.text("task"),
            context.text("browser_session_ref"), context.number("generation"), context.text("tab_ref"),
            context.text("profile"), context.number("tab_version"))
        val participant = context.text("participant_ref")
        val id = context.text("run_id")
        val actual = WorkflowJournal(root, scope.owner, scope.device, id) { secret }
        val port = object : WorkflowDevicePort {
            override fun signed(operation: String, args: JSONObject, current: () -> Boolean): JSONObject? {
                check(current() && scope.matches(args))
                operations.add(operation)
                return when (operation) {
                    "workflow_list" -> JSONObject().put("runs", JSONArray().put(context))
                    "workflow_context" -> context.copyObject()
                    "workflow_claim" -> {
                        check(args.text("binding_id") == claim.text("binding_id") && args.text("run_id") == id)
                        claim.copyObject()
                    }
                    else -> error("Unexpected operation")
                }
            }

            override fun ownerPause(run: String, epoch: Long, version: Long, paused: Boolean, current: () -> Boolean) = false
            override fun ownerStop(run: String, epoch: Long) = false
        }
        val source = WorkflowDiscovery(scope, port, { it == null || it == participant }, { captured })
        device = checkNotNull(source.select(source.list().single(), actual::read))
        runtime = NativeWorkflowSession(device, direct, direct, { _, _ -> error("unexpected wake") }, { 0 }, {}, {}, { captured })
        runner = WorkflowRunner(device.program, device.binding, actual, device, this) { captured }
        check(device.start(runner))
        check(operations == listOf("workflow_list", "workflow_context", "workflow_claim"))
        check(device.program.digest == context.text("program_digest"))
        check(device.binding.inputRef == context.text("input_ref") && device.binding.bindingId == context.text("binding_id"))
        check(device.program.digest == fingerprint(context.text("program").toByteArray(Charsets.UTF_8)))
        val row = checkNotNull(actual.read())
        check(row.text("binding") == device.binding.pin() && row.text("program") == device.program.digest)
        val cursor = row.getJSONObject("cursor")
        val values = cursor.getJSONObject("inputs")
        check(values.get("again") == false && values.number("limit") == 12L && values.length() == 2)
        check(fingerprint(values.toString().toByteArray()) == device.binding.inputDigest)
        check(Cursor(cursor).matchesCheckpoint(claim.getJSONObject("checkpoint"), device.program, device.binding))
        println("A42 imported OS-L70 context and leased input snapshot " + device.program.digest)
    }

    @JvmStatic fun main(args: Array<String>) {
        var scenarios = 0
        fun scenario(name: String, page: Boolean = false, body: NativeHarness.() -> Unit) {
            NativeHarness(page).use(body)
            scenarios++
            println("A42 native passed: " + name)
        }
        scenario("Core context bytes, typed grant and exact encrypted checkpoint") { coreHandoff() }
        scenario("no implicit selection, no forged row and no repeated tap") {
            val offered = discovery.list().single()
            check(discovery.select(offered.copy(), journal::read) == null)
            check(discovery.select(offered, journal::read) == null)
            check(operations == listOf("workflow_list"))
        }
        scenario("typed input snapshot, single initial claim, deadline and encrypted output") {
            start()
            check(version == 1L && operations.count { it == "workflow_claim" } == 1)
            next()
            check(version == 2L && runner.status()?.state == "waiting")
            now += 200
            next()
            next()
            check(runner.status()?.state == "done" && reports.single() == "Run done")
            check(journal.read()!!.getJSONObject("cursor").getJSONObject("outputs").text("title") == inputs.text("title"))
            Files.walk(root).use { paths -> paths.filter { it.fileName.toString() == "checkpoint" }.forEach {
                check(!String(Files.readAllBytes(it)).contains(inputs.text("title")))
            } }
        }
        scenario("context digest mismatch denied before claim") {
            mutate = { it.put("program_digest", "0".repeat(64)) }
            check(runCatching { select() }.isFailure && "workflow_claim" !in operations)
        }
        scenario("changed tab denied before claim") {
            mutate = { it.put("tab_version", 2) }
            check(runCatching { select() }.isFailure && "workflow_claim" !in operations)
        }
        scenario("typed argument mismatch never starts") {
            inputs.put("title", 1)
            check(runCatching { select() }.isFailure && journal.read() == null)
        }
        scenario("page grant missing before claim", true) {
            mutate = { it.put("versions", JSONObject()) }
            check(select() == null && "workflow_claim" !in operations)
        }
        scenario("missing installed observation port never executes", true) {
            start(false)
            check(journal.read() == null && "workflow_advance" !in operations)
        }
        scenario("exact current tab observation advances once", true) {
            start()
            next()
            val wait = checkNotNull(runtime.waiting())
            val sample = WorkflowObservation(wait.stamp, seat.task, 2, seat.tab, seat.profile, 1, "ready",
                "page_ready", wait.alias, "resource", "revision", now, now + 50)
            runtime.observation(sample.copy(tabVersion = 2))
            check(version == 2L)
            runtime.observation(sample)
            check(version == 4L && runner.status()?.state == "done")
            runtime.observation(sample)
            check(version == 4L)
        }
        scenario("paired owner controls preserve the exact waiting step") {
            start()
            next()
            runtime.pause(true)
            check(device.projection()?.ownerPaused == true && version == 3L)
            next()
            check(version == 3L)
            runtime.pause(false)
            check(device.projection()?.ownerPaused == false && runner.status()?.stamp?.version == 4L)
            check("workflow_control_receipt" in operations)
        }
        scenario("resume requires explicit owner action and a fresh row") {
            start()
            next()
            runtime.pause(true)
            val row = discovery.list().single()
            check(discovery.resume(row) && !discovery.resume(row))
            check(!paused && version == 4L)
        }
        scenario("restart reads only the encrypted predecessor") {
            start()
            next()
            runtime.cancel(run)
            timers.clear()
            start()
            check(version == 2L && runner.status()?.state == "waiting")
            check(operations.count { it == "workflow_claim" } == 2)
        }
        scenario("Stop between initial lease and first checkpoint withdraws the selected run") {
            device = checkNotNull(select())
            runner = WorkflowRunner(device.program, device.binding, journal, device, this) { now }
            check(journal.read() == null && !runner.syncStop() && !fallback)
            runner.retire()
            device.retire()
            present = false
            check(!runner.stop() && runner.syncStop() && fallback)
            check("workflow_advance" !in operations && journal.read() == null)
        }
        scenario("withdrawal prevents callbacks and uses owner Stop fallback") {
            start()
            present = false
            runner.retire()
            check(runner.stop() && runner.syncStop() && fallback)
            next()
            check(version == 1L && runner.status()?.state == "stopped")
        }
        scenario("lost reply cannot infer commit across retirement") {
            lost = true
            start()
            check(runner.status()?.awaitingCommit == true && !runtime.current())
        }
        scenario("absent destination grant denies before claim") {
            prepareWrite()
            mutate = { it.put("capabilities", JSONArray()) }
            check(select() == null && "workflow_claim" !in operations)
        }
        scenario("manager receipt and approval advance separately without redispatch") {
            prepareWrite()
            start()
            repeat(2) { next() }
            check(runtime.classifying("save_request", 2, "d".repeat(64), "candidate_v2"))
            check(!runtime.classifying("save_request", 3, "d".repeat(64), "candidate_v2"))
            check(!runtime.classifying("save_request", 2, "d".repeat(64), "different_version"))
            repeat(7) { next() }
            check(receipts == listOf("saved_stage", "owner_decision"))
            check(actions == listOf("preview", "review", "save"))
            check(runner.status()?.state == "pending")
            admitted = true
            next()
            next()
            check(receipts.last() == "candidate_v2" && runner.status()?.state == "done")
            check(operations.count { it == "workflow_effect" } == 3)
        }
        scenario("manager admission during restart can only recover the exact issued delivery") {
            prepareWrite()
            start()
            repeat(8) { next() }
            check(actions.last() == "save" && receipts.size == 2)
            check(runner.suspendForOwner())
            timers.clear()
            admitted = true
            start()
            check(device.reconcileOnly && receipts.last() == "candidate_v2")
            next()
            check(runner.status()?.state == "done" && operations.count { it == "workflow_effect" } == 3)
        }
        scenario("denied approval does not offer a workspace write") {
            prepareWrite()
            denied = true
            start()
            repeat(6) { next() }
            check("save" !in actions && runner.status()?.state == "failed")
        }
        scenario("superseded decision digest interrupts before write") {
            prepareWrite()
            corrupt = true
            start()
            repeat(6) { next() }
            check("save" !in actions && !runtime.current() && receipts == listOf("saved_stage"))
        }
        scenario("Stop wins while manager receipt is pending") {
            prepareWrite()
            start()
            repeat(8) { next() }
            check(actions.last() == "save")
            check(runner.stop() && runner.syncStop() && fallback)
            admitted = true
            next()
            check(receipts.size == 2 && runner.status()?.state == "stopped")
        }
        println("A42 native: $scenarios scenarios passed")
    }
}
