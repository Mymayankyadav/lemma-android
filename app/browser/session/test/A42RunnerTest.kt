package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import javax.crypto.KeyGenerator
import org.json.JSONArray
import org.json.JSONObject

/** Deterministic local substitute for the authenticated worker. Claims consume queued deliveries once. */
private class Authority(private val now: () -> Long) : WorkflowAuthority {
    var version = 0L
    var epoch = 0L
    var leasedUntil = 0L
    var online = true
    var ownerPaused = false
    var controls: JSONObject? = null
    fun pauseResume(run: String) {
        val history = JSONArray()
        val prior = version
        for (kind in listOf("owner_pause", "owner_resume")) {
            history.put(JSONObject().put("kind", kind).put("version", ++version).put("epoch", epoch))
        }
        leasedUntil = 0
        controls = JSONObject().put("run_id", run).put("generation", 9).put("epoch", epoch)
            .put("from_version", prior).put("version", version).put("checkpoint", checkpoint.copyObject())
            .put("controls", history)
        ownerPaused = false
    }
    override fun controlReceipt(run: String, fromVersion: Long) = controls?.copyObject()
    var loseAck = false
    var beforeAck: () -> Unit = {}
    var corruptDelivery = false
    private var held = ""
    var checkpoint = JSONObject().put("state", "running").put("node_id", "start").put("loop_path", JSONArray())
        .put("steps", 0).put("value_ref", "inputs-01")
    private val pending = mutableListOf<JSONObject>()
    val batches = mutableListOf<JSONObject>()
    private val acknowledgements = mutableMapOf<String, JSONObject>()

    @Synchronized override fun claim(run: String, epoch: Long): JSONObject? {
        if (ownerPaused || !online || this.epoch != epoch || now() < leasedUntil) return null
        held = UUID.randomUUID().toString()
        leasedUntil = now() + 1_000L
        val result = RunStamp(run, 1, epoch, version).event("lease")
            .put("lease_until", Instant.ofEpochMilli(leasedUntil)).put("lease_id", held)
            .put("deadline", Instant.ofEpochMilli(3_600_000L)).put("plan_id", "fixture-plan")
            .put("binding_id", "binding-1").put("pending", jsonArray(pending)).put("checkpoint", checkpoint)
        if (corruptDelivery) pending.firstOrNull()?.put("ordinal", 8)
        pending.clear()
        return result.copyObject()
    }

    @Synchronized override fun advance(batch: JSONObject): JSONObject? {
        if (!online) return null
        val event = batch.text("event_id")
        acknowledgements[event]?.let { return it.copyObject() }
        check(batch.number("expected_version") == version && batch.number("epoch") == epoch)
        check(now() < leasedUntil && batch.text("lease_id") == held)
        check(batch.number("protocol_version") == 3L && batch.text("binding_id") == "binding-1")
        val requests = batch.rows("requests")
        val ids = requests.map { request ->
            val id = UUID.randomUUID().toString()
            pending.add(request.copyObject().put("delivery_id", id).put("assignment_id", UUID.randomUUID())
                .put("expires_at", Instant.ofEpochMilli(now() + request.number("ttl_ms"))))
            id
        }
        checkpoint = batch.getJSONObject("checkpoint")
        batches.add(batch)
        version++
        leasedUntil = 0
        val ack = JSONObject().put("run_id", batch.text("run_id")).put("event_id", event)
            .put("epoch", epoch).put("version", version).put("deliveries", jsonArray(ids))
        acknowledgements[event] = ack
        beforeAck()
        if (loseAck) {
            loseAck = false
            return null
        }
        return ack.copyObject()
    }

    override fun stop(run: String, epoch: Long): Boolean {
        if (!online || epoch != this.epoch) return false
        this.epoch++
        pending.clear()
        return true
    }
}

private fun effectProgram(readOnly: Boolean, waiting: Boolean): WorkflowProgram {
    val plan = coreVectors().getJSONObject("programs").getJSONObject("nested")
    val rows = plan.rows("instructions")
    val ops = listOf(0, 8, 9, 10, 11, 12).mapIndexed { index, n ->
        rows[n].copyObject().apply { if (index < 5) put("next", index + 1) }
    }
    fun source(name: String) = JSONObject().put("kind", "input").put("port", name)
    ops[1].put("document", source("file"))
    ops[4].put("message", source("alert"))
    ops[5].put("outputs", JSONArray())
    val ports = listOf("file" to "document", "alert" to "text").map { (name, type) ->
        JSONObject().put("name", name).put("value_type", type).put("unit", "none")
    }
    val code = when {
        waiting -> listOf(ops[0], coreVectors().getJSONObject("programs").getJSONObject("waiting").rows("instructions")[1], ops.last())
        readOnly -> listOf(ops[0], rows[2].copyObject().put("next", 2), ops.last())
        else -> ops
    }
    return WorkflowProgram(plan.put("instructions", jsonArray(code)).put("input_schema", jsonArray(ports)).toString())
}

private class Harness(readOnly: Boolean, waiting: Boolean) : WorkflowDrive, AutoCloseable {
    val directory = Files.createTempDirectory("a42-replay")
    val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    val run = UUID.randomUUID().toString()
    val inputs = JSONObject().put("file", "opaque-document-handle").put("alert", "private-test-message")
    val binding = WorkflowBinding("owner", "phone", "task", "session", "binding-1", 9, "t1", "personal", 2, 200_000,
        "inputs-01", fingerprint(inputs.toString().toByteArray()))
    val program = effectProgram(readOnly, waiting)
    var now = 10L
    val authority = Authority { now }
    val journal = WorkflowJournal(directory, binding.owner, binding.device, run) { key }
    var state = LiveWorkflow(binding, 0, program.digest, true, true, true, true, true, 1, mapOf("workspace" to 1L))
    val calls = mutableListOf<DriveDispatch>()
    fun runner() = WorkflowRunner(program, binding, journal, authority, this) { now }
    var client = runner()
    var cancelled = 0
    var throwAfterDispatch = false

    override fun live() = state.copy(serviceVersion = authority.version, ownerPaused = authority.ownerPaused)
    private fun admitted(call: DriveDispatch) {
        check(call.current())
        check(journal.read()!!.getJSONObject("issued").has(call.delivery))
        calls.add(call)
        if (throwAfterDispatch) error("Simulated lost reply")
    }
    override fun observe(call: DriveDispatch) = admitted(call)
    override fun consult(call: DriveDispatch) = admitted(call)
    override fun transform(call: DriveDispatch) = admitted(call)
    var card: DriveRevision? = DriveRevision("stage-receipt", null, "workspace", 1, "request-1234", 2, "e".repeat(64))
    override fun revision(stage: String, decision: String?) = card?.copy(decisionRef = decision)
    override fun review(call: DriveDispatch) {
        check(call.inputs.text("stage") == "stage-receipt")
        admitted(call)
    }
    override fun stage(call: DriveDispatch, alias: String, expectedVersion: Long) {
        check(alias == "workspace" && expectedVersion == 1L && call.inputs.text("document") == "opaque-document-handle")
        admitted(call)
    }
    override fun write(call: DriveDispatch, alias: String, expectedVersion: Long) {
        check(alias == "workspace" && expectedVersion == 1L && call.inputs.text("decision") == "approval-receipt")
        check(call.inputs.text("stage") == "stage-receipt")
        admitted(call)
    }
    override fun notifyOwner(call: DriveDispatch) = admitted(call)
    override fun cancel() { cancelled++ }

    fun start() {
        check(client.start(inputs))
        check(!client.start(inputs))
        check(client.tick())
        check(client.tick())
        check(client.status()!!.state == "pending")
    }
    fun restart() {
        now += 1_100
        client = runner()
    }
    fun confirm(call: DriveDispatch, recovered: Boolean = false) {
        val approval = call.op.text("kind") == "request_approval"
        val receipt = if (approval) "approval-receipt" else call.op.text("kind") + "-receipt"
        if (recovered) {
            check(!client.complete(call.delivery, JSONObject(), "result-handle", receipt, approval))
            check(client.reconcile(call.delivery, JSONObject(), "result-handle", receipt, approval))
        } else check(client.complete(call.delivery, JSONObject(), "result-handle", receipt, approval))
    }
    override fun close() { directory.toFile().deleteRecursively() }
}

object A42RunnerTest {
    @JvmStatic fun main(args: Array<String>) {
        var count = 0
        val batches = args.firstOrNull()?.let { java.io.File(it).apply { writeText("") } }
        fun scenario(name: String, readOnly: Boolean = false, waiting: Boolean = false, test: Harness.() -> Unit) {
            Harness(readOnly, waiting).use { fixture ->
                fixture.test()
                fixture.authority.batches.forEach { batches?.appendText(it.toString() + "\n") }
            }
            println("A42 passed: $name")
            count++
        }

        scenario("restart before and after stage, owner review, write and notification") {
            start()
            for (kind in listOf("stage", "request_approval", "write", "notify")) {
                restart()
                check(client.dispatch() == 1)
                val call = calls.last()
                check(call.op.text("kind") == kind)
                check(client.dispatch() == 0)
                restart()
                check(client.dispatch() == 0)
                check(client.uncertain(call.delivery))
                check(client.status()!!.state == "needs_reconciliation")
                restart()
                check(client.dispatch() == 0)
                confirm(call, recovered = true)
                check(!client.complete(call.delivery, JSONObject(), "result-handle", "duplicate"))
                check(client.tick())
            }
            check(client.status()!!.state == "done" && calls.size == 4)
            check(authority.batches.none { "private-test-message" in it.toString() || "opaque-document-handle" in it.toString() })
        }

        scenario("Core approval links to the exact native revision and never follows a replacement") {
            start()
            check(client.dispatch() == 1)
            confirm(calls.single())
            val reviewed = checkNotNull(card)
            card = null
            check(!client.tick())
            card = reviewed
            check(client.tick())
            val request = authority.batches.last().rows("requests").single()
            check(request.text("operation") == "approval" && request.text("input_ref") == reviewed.ref)
            check(reviewed.digest !in request.toString())
            check(client.dispatch() == 1)
            confirm(calls.last())
            check(client.tick())
            card = reviewed.copy(revision = reviewed.revision + 1, digest = "f".repeat(64))
            check(client.dispatch() == 0 && calls.size == 2)
        }

        scenario("native decision denial never reaches write") {
            start()
            check(client.dispatch() == 1)
            confirm(calls.last())
            check(client.tick() && client.dispatch() == 1)
            check(client.complete(calls.last().delivery, JSONObject(), "denial-handle", approved = false))
            check(client.status()!!.reason == "denied" && client.dispatch() == 0)
        }

        scenario("missing receipt and exception cannot replay an effect") {
            start()
            throwAfterDispatch = true
            check(client.dispatch() == 0)
            val delivery = calls.single().delivery
            check(client.status()!!.state == "needs_reconciliation")
            check(client.complete(delivery, JSONObject(), "result-handle"))
            check(client.status()!!.reason == "missing_receipt")
            restart()
            check(client.dispatch() == 0)
            confirm(calls.single(), recovered = true)
        }

        scenario("offline Stop retires late replies across restart even with features off") {
            start()
            check(client.dispatch() == 1)
            val call = calls.single()
            state = state.copy(workflows = false, runtime = false)
            authority.online = false
            check(client.stop() && !client.syncStop() && !call.current())
            check(!client.complete(call.delivery, JSONObject(), "result-handle", "late"))
            restart()
            check(client.status()!!.stopPending && client.status()!!.stamp.epoch == 1L)
            authority.online = true
            check(client.syncStop() && !client.syncStop() && !client.status()!!.stopPending)
            check(client.status()!!.state == "stopped" && authority.epoch == 1L)
        }

        scenario("binding, owner, visibility, lease and expected output version fenced") {
            start()
            val original = state
            val changes = listOf(binding.copy(owner = "other"), binding.copy(device = "other"),
                binding.copy(task = "different"), binding.copy(session = "new"), binding.copy(generation = 12),
                binding.copy(tab = "t2"), binding.copy(tabVersion = 8), binding.copy(profile = "private"))
            for (changed in changes.map { original.copy(binding = it) } + listOf(
                original.copy(workflows = false), original.copy(runtime = false), original.copy(ownerPresent = false),
                original.copy(activeDevice = false), original.copy(visibleWatch = false), original.copy(selectedCount = 2),
                original.copy(epoch = 1), original.copy(versions = mapOf("workspace" to 2L)),
                original.copy(programDigest = "different"))) {
                state = changed
                check(client.dispatch() == 0)
            }
            state = original
            check(calls.isEmpty() && client.dispatch() == 1)
            val call = calls.single()
            check(call.current())
            now += 1_000
            check(!call.current())
            now = binding.expiresAt
            check(!client.complete(call.delivery, JSONObject(), "result-handle", "late"))
            check(client.status()!!.state == "expired" && client.dispatch() == 0)
        }

        scenario("takeover and resume cannot reactivate captured dispatch") {
            start()
            check(client.dispatch() == 1)
            val call = calls.single()
            check(client.suspendForOwner() && !call.current())
            check(!client.complete(call.delivery, JSONObject(), "result-handle", "late"))
            val saved = state
            state = state.copy(ownerPresent = false)
            check(!client.resume())
            state = saved
            check(client.resume() && !call.current() && client.dispatch() == 0)
            check(!client.complete(call.delivery, JSONObject(), "result-handle", "stale-after-resume"))
            confirm(call, recovered = true)
        }

        scenario("session retirement fences callbacks before the background checkpoint") {
            start()
            check(client.dispatch() == 1)
            val old = client
            val call = calls.single()
            old.retire()
            check(!call.current() && !old.complete(call.delivery, JSONObject(), "result-handle", "late"))
            check(old.suspendForOwner() && !old.resume())
            restart()
            check(client.status()!!.state == "paused" && client.resume() && !call.current())
            confirm(call, recovered = true)
            check(old.dispatch() == 0 && calls.size == 1)
        }

        scenario("competing runners cannot consume the same lease") {
            start()
            val peer = runner()
            val ready = CountDownLatch(1)
            val workers = listOf(client, peer).map { runner ->
                CompletableFuture.supplyAsync { ready.await(); runner.dispatch() }
            }
            ready.countDown()
            check(workers.sumOf { it.get(10, TimeUnit.SECONDS) } == 1 && calls.size == 1)
        }

        scenario("two devices with independent journals cannot start the same leased run") {
            check(client.start(inputs))
            val other = binding.copy(device = "second-phone")
            val separate = WorkflowJournal(directory, other.owner, other.device, run) { key }
            val peer = WorkflowRunner(program, other, separate, authority, this) { now }
            val original = state
            state = original.copy(binding = other)
            check(!peer.start(inputs) && separate.read() == null)
            state = original
            check(client.tick())
            state = original.copy(binding = other)
            check(!peer.start(inputs) && peer.dispatch() == 0 && separate.read() == null)
        }

        scenario("verified owner controls preserve native takeover and the exact pending operation") {
            start()
            val prior = client.status()!!
            check(client.suspendForOwner())
            authority.ownerPaused = true
            check(!client.resume() && client.dispatch() == 0)
            authority.pauseResume(run)
            check(!client.resume())
            check(client.acknowledgeOwnerResume())
            val after = client.status()!!
            check(after.stamp.version == prior.stamp.version + 2 && after.deliveries == prior.deliveries)
            check(after.state == "paused" && client.dispatch() == 0)
            check(client.resume() && client.dispatch() == 1 && calls.single().delivery in prior.deliveries)
        }

        scenario("owner controls cannot resume an issued effect without a durable receipt") {
            start()
            check(client.dispatch() == 1)
            val call = calls.single()
            authority.pauseResume(run)
            check(!client.acknowledgeOwnerResume() && !call.current())
            check(!client.complete(call.delivery, JSONObject(), "result-handle", "late"))
            check(client.dispatch() == 0 && calls.size == 1)
        }

        scenario("owner controls cannot skip a missing event or a changed checkpoint", readOnly = true) {
            start()
            val prior = client.status()!!
            check(client.dispatch() == 1)
            val call = calls.single()
            authority.ownerPaused = true
            check(!call.current())
            authority.pauseResume(run)
            check(!call.current() && !client.complete(call.delivery, JSONObject(), "result-handle", "stale"))
            val authentic = authority.controls!!.copyObject()
            for (change in listOf<(JSONObject) -> Unit>(
                { it.put("generation", 11) }, { it.put("epoch", 2) }, { it.put("from_version", 0) },
                { it.getJSONObject("checkpoint").put("steps", 99) },
                { it.getJSONObject("checkpoint").put("value_ref", "other-reference") },
                { it.rows("controls").first().put("kind", "write") },
                { it.rows("controls").last().put("version", 99) },
                { it.rows("controls").last().put("epoch", 1) },
            )) {
                authority.controls = authentic.copyObject().also(change)
                check(!client.acknowledgeOwnerResume() && client.status()!!.stamp == prior.stamp)
            }
            authority.controls = authentic
            check(client.acknowledgeOwnerResume())
            check(client.dispatch() == 0 && !call.current())
            check(!client.complete(call.delivery, JSONObject(), "result-handle", "stale"))
            check(client.uncertain(call.delivery) && client.status()!!.state == "needs_reconciliation")
            check(!client.acknowledgeOwnerResume())
            check(client.reconcile(call.delivery, JSONObject().put("reading", 9).put("again", false),
                "result-handle", "read-receipt"))
            check(calls.size == 1)
        }

        scenario("only a fresh active-step B53 observation can satisfy a tab wait", waiting = true) {
            check(client.start(inputs) && client.tick() && client.tick())
            val stamp = client.status()!!.stamp
            val sample = WorkflowObservation(stamp, binding.task, binding.generation, binding.tab,
                binding.profile, binding.tabVersion, "ready", "page_ready", "selected_tab",
                "resource-1", "source-1", 10, 30)
            state = state.copy(observation = sample, elapsedMillis = 30)
            check(!client.observation(sample))
            state = state.copy(elapsedMillis = 20)
            check(!client.signal(stamp, "page_ready", "selected_tab", 1))
            check(!client.observation(sample.copy(sourceRevision = "old")))
            check(!client.observation(sample.copy(resourceId = "other")))
            for (bad in listOf(sample.copy(tabVersion = 1), sample.copy(step = "other"),
                sample.copy(generation = binding.generation + 1), sample.copy(profile = "private"))) {
                state = state.copy(observation = bad)
                check(!client.observation(bad))
            }
            state = state.copy(observation = sample)
            check(client.observation(sample) && !client.observation(sample))
            check(client.tick() && client.status()!!.state == "done")
            check(authority.batches.none { "resource-1" in it.toString() || "source-1" in it.toString() })
        }

        scenario("safe read retry keeps its operation key and changes its delivery", readOnly = true) {
            start()
            check(client.dispatch() == 1)
            val first = calls.single()
            check(client.failed(first.delivery, confirmedRetryableRead = true))
            check(!first.current() && client.dispatch() == 1)
            val retry = calls.last()
            check(first.key == retry.key && first.delivery != retry.delivery && retry.attempt == 1L)
            val reading = JSONObject().put("reading", 15).put("again", false)
            check(!client.complete(first.delivery, reading, "late-result"))
            check(client.complete(retry.delivery, reading, "read-result"))
            check(client.tick() && client.status()!!.state == "done")
            check(authority.batches.flatMap { it.rows("requests") }.map { it.text("input_ref") }.distinct().size == 1)
        }

        scenario("reviewed version must still be current at write and at final handoff") {
            start()
            repeat(2) {
                check(client.dispatch() == 1)
                confirm(calls.last())
                check(client.tick())
            }
            val reviewed = state
            state = reviewed.copy(versions = mapOf("workspace" to 2L))
            check(client.dispatch() == 0 && calls.size == 2)
            state = reviewed
            check(client.dispatch() == 1 && calls.last().op.text("kind") == "write")
            state = reviewed.copy(versions = emptyMap())
            check(!calls.last().current())
        }

        scenario("pinned inputs and authenticated server checkpoint must agree") {
            check(!client.start(inputs.copyObject().put("file", "replacement")))
            authority.checkpoint.put("value_ref", "different")
            check(!client.start(inputs) && journal.read() == null)
        }

        scenario("crash between a consumed claim and the local issue marker cannot replay") {
            start()
            val delivery = client.status()!!.deliveries.single()
            check(authority.claim(run, 0)!!.rows("pending").size == 1)
            restart()
            check(client.dispatch() == 0 && calls.isEmpty())
            check(!client.complete(delivery, JSONObject(), "result-handle", "unverified"))
            check(client.uncertain(delivery) && client.status()!!.state == "needs_reconciliation")
            check(client.reconcile(delivery, JSONObject(), "result-handle", "stage-receipt"))
            check(client.status()!!.state == "running" && calls.isEmpty())
        }

        scenario("an unsent receipt survives native suspension and an expired lease") {
            start()
            check(client.dispatch() == 1)
            val call = calls.single()
            authority.online = false
            check(!client.complete(call.delivery, JSONObject(), "result-handle", "stage-receipt"))
            val outbox = journal.read()!!.getJSONObject("outbox")
            check(client.status()!!.awaitingCommit && client.suspendForOwner())
            restart()
            authority.online = true
            check(client.resume() && client.dispatch() == 0 && client.flush())
            val event = authority.batches.last()
            check(event.text("lease_id") != outbox.text("lease_id") && event.text("event_id") == outbox.text("event_id"))
            check(event.rows("receipts").single().text("delivery_id") == call.delivery)
            check(calls.size == 1 && !client.status()!!.awaitingCommit && !call.current())
        }

        scenario("an expired unsent event cannot renew against a different predecessor") {
            check(client.start(inputs))
            authority.online = false
            check(!client.tick() && client.status()!!.awaitingCommit)
            restart()
            authority.online = true
            authority.checkpoint.put("value_ref", "replaced-input")
            check(!client.flush() && client.status()!!.awaitingCommit && calls.isEmpty())
        }

        scenario("lost core acknowledgement replays only the same event") {
            check(client.start(inputs))
            authority.loseAck = true
            check(!client.tick() && client.status()!!.awaitingCommit)
            restart()
            check(!client.tick() && client.flush())
            check(authority.version == 1L && authority.batches.size == 1 && calls.isEmpty())
        }

        scenario("Stop during a blocked acknowledgement wins") {
            check(client.start(inputs))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            authority.beforeAck = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
            val writer = CompletableFuture.supplyAsync { client.tick() }
            check(entered.await(10, TimeUnit.SECONDS))
            try { check(client.stop()) } finally { release.countDown() }
            check(!writer.get(10, TimeUnit.SECONDS))
            check(client.status()!!.state == "stopped" && !client.flush() && calls.isEmpty())
        }

        scenario("wrong delivery ordinal cannot reach the native seat") {
            start()
            authority.corruptDelivery = true
            check(client.dispatch() == 0 && calls.isEmpty())
        }

        scenario("sealed state, conflicting local writer, tampering and erase") {
            start()
            val old = journal.read()!!
            check(!journal.replace(old.number("serial") - 1, old))
            val file = Files.walk(directory).use { paths -> paths.filter { it.fileName.toString() == "checkpoint" }.findFirst().get() }
            val bytes = Files.readAllBytes(file)
            check("private-test-message" !in bytes.toString(Charsets.UTF_8))
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            Files.write(file, bytes)
            check(runCatching { client.dispatch() }.isFailure && calls.isEmpty())
            journal.erase()
            check(journal.read() == null)
        }
        println("A42 $count runner scenarios passed")
    }
}
