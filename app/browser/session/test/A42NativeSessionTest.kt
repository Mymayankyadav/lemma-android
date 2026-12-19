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
private class NativeHarness(val pageReady: Boolean = false) : WorkflowDevicePort, WorkflowDrive, AutoCloseable {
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
    var checkpoint = JSONObject("""{"node_id":"start","state":"running","loop_path":[],"steps":0,"value_ref":"original_inputs"}""")
    lateinit var device: WorkflowDeviceSession
    lateinit var runtime: NativeWorkflowSession
    lateinit var runner: WorkflowRunner
    val discovery = WorkflowDiscovery(seat, this, { p -> present && (p == null || p == "main_actor") }, { now })
    var mutate: (JSONObject) -> Unit = {}
    var active = ""
    var fallback = false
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
                mutate(this)
            }
            "workflow_claim" -> {
                check(!paused && args.text("binding_id") == "seat_binding" && args.text("run_id") == run)
                active = id()
                choice().put("checkpoint", checkpoint).put("inputs", if (version == 0L) inputs else JSONObject())
                    .put("binding_id", "seat_binding").put("lease_id", active).put("lease_until", date(now + 500))
                    .put("deadline", date(60_000)).put("pending", JSONArray())
            }
            "workflow_advance" -> {
                val batch = args.getJSONObject("batch")
                check(batch.text("lease_id") == active && batch.number("expected_version") == version)
                checkpoint = batch.getJSONObject("checkpoint")
                ++version
                if (lost) { present = false; return null }
                choice().put("event_id", batch.text("event_id")).put("deliveries", JSONArray())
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
        fallback = true
        return true
    }

    fun select() = discovery.select(discovery.list().single(), journal::read)
    fun start(mount: Boolean = pageReady) {
        device = checkNotNull(select())
        runtime = NativeWorkflowSession(device, direct, direct, { _, task -> timers.add(task) },
            { now }, { reports.add(it) }, {}, { now })
        runner = WorkflowRunner(device.program, device.binding, journal, device, this) { now }
        if (mount) runtime.observationPort(true)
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
    @JvmStatic fun main(args: Array<String>) {
        var scenarios = 0
        fun scenario(name: String, page: Boolean = false, body: NativeHarness.() -> Unit) {
            NativeHarness(page).use(body)
            scenarios++
            println("A42 native passed: " + name)
        }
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
        println("A42 native: $scenarios scenarios passed")
    }
}
