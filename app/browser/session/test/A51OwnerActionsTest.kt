package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.drive.workflow.PendingStop
import io.github.mymayankyadav.lemma.browser.drive.workflow.StopAttempt
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowJournal
import io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowStops
import io.github.mymayankyadav.lemma.browser.securefill.DriveOwnerApproval
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.shell.companion.drive.*

/** Stop and Revoke only take access away, so neither may be lost.
 * The host, the decisions and the slot are production code. */
object A51OwnerActionsTest {
    private const val DAY = 86_400_000L
    private const val MINUTE = 60_000L
    private val task = PendingStop("task_12345")

    /** Only the files outlive a process. */
    private class Phone(private val root: Path) {
        val owner = UUID.randomUUID().toString()
        val sent = mutableListOf<PendingStop>()
        var online = false
        var broken = false
        var now = 1_000_000L
        val slots = mutableMapOf<String, WorkflowJournal>()
        lateinit var stops: WorkflowStops
        init { restart() }

        fun journal(device: String, id: String) = WorkflowJournal(root, owner, device, id) {
            check(!broken) { "Storage is not available" }
            SecretKeySpec(ByteArray(32) { 7 }, "AES") as SecretKey
        }
        fun restart() {
            stops = WorkflowStops(journal("native-phone", "stop-queue-v1"), { now }) {
                check(!it.wholeTask) { "A whole task has no checkpoint" }
                slots[it.run] ?: error("Unreadable checkpoint")
            }
        }
        fun post(stop: PendingStop): Boolean { sent += stop; return online }
        fun begin() = stops.begin(task, ::post)
        fun send(elapsed: Long) = stops.send(elapsed, ::post)
    }

    private fun scenario(name: String, body: Phone.() -> Unit) {
        val root = Files.createTempDirectory("a51-stops")
        try { Phone(root).body() } finally { root.toFile().deleteRecursively() }
        println("A51 Stop passed: $name")
    }

    private fun stops() {
        scenario("a Stop without a connection is sent again after a restart") {
            check(begin() == StopAttempt.WAITING)
            restart()
            check(send(0) == MINUTE)
            online = true
            check(send(MINUTE) == null && send(2 * MINUTE) == null && sent == List(3) { task })
        }
        scenario("a Stop is stored before it is sent") {
            var kept = false
            val result = stops.begin(task) {
                restart()
                online = true
                kept = send(0) == null && sent.single() == task
                false
            }
            check(result == StopAttempt.WAITING && kept)
        }
        scenario("a confirmed Stop leaves nothing to send") {
            online = true
            check(begin() == StopAttempt.CONFIRMED && send(0) == null && sent.size == 1)
        }
        scenario("a phone that cannot store the Stop still sends it") {
            broken = true
            check(begin() == StopAttempt.LOST && sent.size == 1)
            online = true
            check(begin() == StopAttempt.CONFIRMED && sent.size == 2)
        }
        scenario("a Stop for a task ends with the task, a Stop for a run stays") {
            val run = PendingStop("task_12345", UUID.randomUUID().toString(), UUID.randomUUID().toString())
            begin()
            stops.add(run)
            now += DAY - 1
            check(send(0) != null && sent == List(2) { task })
            now++
            online = true
            slots[run.run] = journal(run.device, run.run)
            check(send(DAY) == null && sent == List(2) { task } + run)
        }
        scenario("a checkpoint that cannot be read does not hold back the others") {
            val run = PendingStop("task_other1", UUID.randomUUID().toString(), UUID.randomUUID().toString())
            stops.add(run)
            stops.add(task)
            online = true
            check(send(0) == MINUTE && send(MINUTE) != null && sent == listOf(run, task, run))
            slots[run.run] = journal(run.device, run.run)
            check(send(DAY) == null && !stops.waiting(run.run))
        }
    }

    private class Browser {
        val operations = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val replies = mutableListOf<DecisionOutcome>()
        val sent = mutableListOf<String>()
        val waiting = ArrayDeque<Runnable>()
        val task = DriveTaskRef("task_12345")
        val worker = ParticipantRef("worker_12345")
        val session: UUID = UUID.randomUUID()
        private val expires = Instant.now().plusSeconds(120).toString()
        var focused = true
        var looks = 0
        var lostLook = 0
        var patient = true
        var reached = true
        var enabled = true
        var pageCurrent = true
        private val status = JSONObject().put("task", task.value).put("state", "active").put("generation", 0)
            .put("requests", JSONArray()).put("participants", JSONArray().put(JSONObject().put("ref", worker.value)
                .put("role", "worker").put("display_name", "Worker").put("digest", "e".repeat(64)).put("revision", 1)
                .put("state", "active").put("expires_at", expires)))
        private val same = Executor { it.run() }
        lateinit var host: AndroidDriveTaskHost
        val decisions: DriveDecisions = DriveDecisions(same, same, { ++looks != lostLook && focused },
            { domain, ref -> host.presented(domain, ref) }, { host.recheck(it) },
            { _, action, _, signed -> signed(JSONObject().put("action", action)) },
            { signed, _ -> sent += signed.getString("action"); reached }, { host.refresh() },
            recheckRevoke = { host.recheckRevoke(it) })

        init {
            val channel = DriveTaskChannel { op, _, body ->
                operations += op
                when (op) {
                    "create" -> JSONObject().put("ref", task.value)
                    "status" -> status
                    "events" -> JSONArray()
                    "session_start", "session_end" -> status.put("generation", body.getInt("generation") + 1)
                        .put("browser_session_ref", if (op == "session_start") session.toString() else JSONObject.NULL)
                    else -> true
                }
            }
            host = AndroidDriveTaskHost(channel, same, same, { _, _, _ -> null }, AfterSheet(decisions) { action ->
                DriveOwnerApproval.awaitFocus({ patient }, { focused }, { waiting.add(it) }) { action() }
            }, {}, {})
            host.eligible = { enabled }
            host.nativeCurrent = { _, _ -> pageCurrent }
            host.stopTask = { stopped += it.value }
            host.revoked = replies::add
            host.createTask(DriveTaskDraft("Course", "Find a course")) { check(it == task) }
            val binding = checkNotNull(host.session(session))
            binding.activate()
            val tab = DriveTabBinding("t1", 7, DriveTabProfile.PRIVATE)
            binding.observe(tab, "https://one.example.org", listOf(tab))
            host.refresh()
            check(host.snapshot()?.participants?.single()?.ref == worker)
        }

        fun card() = checkNotNull(host.presented("drive-participant-v1", worker.value))
        fun gainFocus() { focused = true; while (waiting.isNotEmpty()) waiting.removeFirst().run() }
    }

    private fun stopNeedsNoChannel() = Browser().run {
        enabled = false
        check(host.snapshot() == null)
        host.stop(DriveTaskRef("task_other1"))
        check(stopped.isEmpty())
        val before = operations.size
        host.stop(task)
        host.stop(task)
        check(stopped == listOf(task.value) && operations.drop(before).none { it == "session_end" })
        enabled = true
        check(host.snapshot() == null)
    }

    private fun revokeWaitsForTheWindow() {
        Browser().run {
            focused = false
            host.revokeParticipant(worker)
            check(sent.isEmpty() && replies.isEmpty())
            gainFocus()
            check(sent == listOf("revoke") && replies == listOf(DecisionOutcome.ACCEPTED))
        }
        Browser().run {
            focused = false
            host.revokeParticipant(worker)
            patient = false
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
            check(sent.isEmpty() && replies == listOf(DecisionOutcome.CHANGED))
        }
    }

    private fun revokeNeedsNoPage() = Browser().run {
        pageCurrent = false
        check(!host.recheck(card()))
        host.revokeParticipant(worker)
        check(sent == listOf("revoke") && replies == listOf(DecisionOutcome.ACCEPTED))
    }

    private fun failedRevokeCanBeRepeated() {
        Browser().run {
            reached = false
            host.revokeParticipant(worker)
            check(replies == listOf(DecisionOutcome.UNAVAILABLE))
            // The first tap already closed every other claim on this card.
            decisions.submit("drive-participant-v1", worker.value, "confirm", null, replies::add)
            check(replies.last() == DecisionOutcome.REFUSED && sent == listOf("revoke"))
            reached = true
            host.revokeParticipant(worker)
            check(replies.last() == DecisionOutcome.ACCEPTED && sent == List(2) { "revoke" })
            host.revokeParticipant(worker)
            check(replies.last() == DecisionOutcome.REFUSED && sent.size == 2)
        }
        // The window may lose its focus at any moment. That never costs the owner the Revoke.
        var look = 1
        do {
            val lost = Browser().run {
                lostLook = looks + look++
                host.revokeParticipant(worker)
                if (sent.isEmpty()) host.revokeParticipant(worker)
                check(sent == listOf("revoke") && replies.last() == DecisionOutcome.ACCEPTED)
                replies.size == 2
            }
        } while (lost)
        check(look > 5)
        // No other action may be sent twice, whatever Core answered.
        Browser().run {
            val gate = OwnerOperationGate()
            for (action in listOf("confirm", "decline")) {
                val ticket = checkNotNull(gate.begin(card(), action))
                check(gate.consume(ticket, card()))
                gate.unconfirmed(ticket)
                check(gate.begin(card(), action) == null)
                gate.clear()
            }
            val ticket = checkNotNull(gate.begin(card(), "revoke"))
            check(gate.consume(ticket, card()) && gate.begin(card(), "revoke") == null)
            gate.unconfirmed(ticket)
            check(gate.begin(card(), "revoke") != null)
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        stops()
        stopNeedsNoChannel()
        revokeWaitsForTheWindow()
        revokeNeedsNoPage()
        failedRevokeCanBeRepeated()
        println("A51_OWNER_ACTIONS_PASS")
    }
}
