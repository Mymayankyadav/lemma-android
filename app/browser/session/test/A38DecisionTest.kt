package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.securefill.DriveOwnerApproval
import io.github.mymayankyadav.lemma.browser.securefill.PersonalReadCompletion
import io.github.mymayankyadav.lemma.browser.securefill.SignedTaskPrompt
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.DecisionOutcome

object A38DecisionTest {
    @JvmStatic fun main(args: Array<String>) {
        val direct = Executor(Runnable::run)
        val first = Instant.now()
        var now = first
        var owner = true
        var version = 1
        val card = OwnerOperationCard("task_12345", "drive-decision-v1", "request_1234", 1, "a".repeat(64),
            4, now.plusSeconds(60))
        var current = card
        var pending: ((JSONObject?) -> Unit)? = null
        var sent = 0
        val replies = mutableListOf<DecisionOutcome>()
        val gate = DriveDecisions(direct, direct, { owner }, { _, _ -> current }, { version == 1 },
            { _, action, valid, reply ->
                check(action == "approve" && valid())
                pending = reply
            }, { _, valid -> check(valid()); sent++; true }, {}, { now })
        fun approve() = gate.submit(card.domain, card.ref, "approve", 1, replies::add)
        approve()
        approve()
        check(replies.single() == DecisionOutcome.REFUSED)
        version = 2
        pending!!(JSONObject())
        check(sent == 0 && replies.last() == DecisionOutcome.CHANGED)
        version = 1
        approve()
        owner = false
        pending!!(JSONObject())
        check(sent == 0)
        owner = true
        approve()
        current = card.copy(digest = "b".repeat(64))
        pending!!(JSONObject())
        check(sent == 0)
        current = card
        approve()
        now = card.expiresAt
        pending!!(JSONObject())
        check(sent == 0 && replies.last() == DecisionOutcome.EXPIRED)
        now = first
        approve()
        pending!!(JSONObject())
        pending!!(JSONObject())
        check(sent == 1 && replies.last() == DecisionOutcome.ACCEPTED)
        approve()
        check(sent == 1 && replies.last() == DecisionOutcome.REFUSED)
        gate.close()
        val account = UUID.randomUUID()
        val enrollment = UUID.randomUUID()
        val device = UUID.randomUUID()
        val id = UUID.randomUUID()
        val exact = DriveOwnerApproval.statement(card, "approve", device, enrollment, "key", id, card.expiresAt.toEpochMilli())
        val json = JSONObject(exact)
        check(json.length() == 12 && json.getString("digest") == card.digest && json.getString("action") == "approve")
        val bytes = DriveDeviceSigner.approvalFrame(card.domain, account, device, id, exact)
        check(!bytes.contentEquals(DriveDeviceSigner.approvalFrame(card.domain, account, device, id, exact + " ")))
        check(!bytes.contentEquals(DriveDeviceSigner.approvalFrame(APPOINTMENT, account, device, id, exact)))
        val grant = card.copy(domain = "drive-participant-v1", scope = """{"resource":"file","resource_ref":"file12345","file_version":4,"access":"upload"}""")
        val signed = DriveOwnerApproval.statement(grant, "grant_scope", device, enrollment, "key", id, card.expiresAt.toEpochMilli())
        check(JSONObject(signed).getJSONObject("scope").getInt("file_version") == 4)
        check(runCatching {
            DriveOwnerApproval.statement(grant, "confirm", device, enrollment, "key", id, card.expiresAt.toEpochMilli())
        }.isFailure)
        personalReadRequiresForeground()
        signatureNeedsFocus()
        signedPromptOwnsOnlyItsLiveWindow(card, first)
        println("A38_DECISION_PASS")
    }

    private fun signedPromptOwnsOnlyItsLiveWindow(card: OwnerOperationCard, start: Instant) {
        var generationLive = true
        var presented = card
        var epoch = 1
        var now = start.toEpochMilli()
        val end = now + 10_000
        val binding = DriveTaskBinding(card.task, card.generation, UUID.randomUUID(),
            { generationLive }, { _, _, _ -> }, {})
        check(!binding.authenticating())
        val prompt = SignedTaskPrompt(card, end) { epoch == 1 && presented == card }
        binding.signedPrompt = { prompt.live(binding.task, binding.generation, now) }
        check(binding.authenticating())
        check(!prompt.live("other_task", binding.generation, now))
        check(!prompt.live(binding.task, binding.generation + 1, now))
        check(!prompt.live(binding.task, binding.generation, end))
        val short = card.copy(expiresAt = start.plusSeconds(1))
        check(!SignedTaskPrompt(short, end) { true }.live(binding.task, binding.generation, now + 1_000))
        generationLive = false
        check(!binding.authenticating())
        generationLive = true
        presented = card.copy(digest = "b".repeat(64))
        check(!binding.authenticating())
        presented = card
        var focused = false
        var queued: Runnable? = null
        var accepted = false
        DriveOwnerApproval.awaitFocus(binding::authenticating, { focused }, { queued = it; true }) {
            binding.signedPrompt = { false }
            accepted = it
        }
        check(binding.authenticating() && !accepted)
        focused = true
        now++
        checkNotNull(queued).run()
        check(accepted && !binding.authenticating())
        epoch++
        check(!prompt.live(binding.task, binding.generation, now))
    }

    private fun signatureNeedsFocus() {
        for (stillLive in listOf(true, false)) {
            var active = true
            var focused = false
            var queued: Runnable? = null
            val sent = mutableListOf<Boolean>()
            DriveOwnerApproval.awaitFocus({ active }, { focused }, { queued = it; true }, sent::add)
            check(sent.isEmpty())
            active = stillLive
            focused = true
            checkNotNull(queued).run()
            check(sent.single() == stillLive)
        }
        DriveOwnerApproval.awaitFocus({ true }, { false }, { false }) { check(!it) }
    }

    private fun personalReadRequiresForeground() {
        var visible = false
        var taskCurrent = true
        var grants = 0
        val completion = PersonalReadCompletion { visible }
        fun verified() = completion.verified({ taskCurrent }) {
            grants++
            completion.onFocus() // Re-entering the foreground callback cannot repeat a grant.
        }
        verified()
        check(grants == 0)
        taskCurrent = false
        visible = true
        completion.onFocus()
        check(grants == 0)
        taskCurrent = true
        completion.onFocus()
        check(grants == 0)
        visible = false
        verified()
        completion.cancel()
        visible = true
        completion.onFocus()
        check(grants == 0)
        visible = false
        verified()
        visible = true
        repeat(2) { completion.onFocus() }
        check(grants == 1)
        verified()
        check(grants == 2)
    }
}
