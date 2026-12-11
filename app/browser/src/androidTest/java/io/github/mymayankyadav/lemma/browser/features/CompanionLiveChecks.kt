package io.github.mymayankyadav.lemma.browser.features

import io.github.mymayankyadav.lemma.gateway.CommandGateway.*
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.watch.ViewSessionMode
import org.lemma.browser.shell.companion.CompanionAttachment
import org.lemma.browser.shell.companion.CompanionEvent
import java.time.Instant
import java.util.UUID

/** Runs on a plain JVM and in the enrolled browser-host runner. */
internal object CompanionLiveChecks {
    @JvmStatic fun main(args: Array<String>) = run()

    fun run() {
        offerAndLeaseFences()
        orderedEventsAndReceipt()
        failureStopsSuffix()
        missingAuditWithholdsReceipt()
        expiryAndEndFenceLateResults()
    }

    private val session = UUID.fromString("cbd2ae31-63c2-478b-952e-f51a07493453")
    private val state = CompanionAttachment(session, 7, Instant.MAX, ViewSessionMode.LIVE)
    private fun steps(vararg kinds: String) = JSONArray().apply {
        kinds.forEach { put(JSONObject().put("kind", it).also { step ->
            if (it == "say") step.put("text", "Answer")
        }) }
    }

    private fun offerAndLeaseFences() {
        val page = "tab" to "https://example.org/"
        val fence = CompanionWatchFence(page)
        val now = Instant.parse("2026-12-11T10:00:00Z")
        val expires = now.plusSeconds(20)
        check(fence.current(null, false, true, false, false, expires, now))
        check(!fence.current(null, false, true, true, false, expires, now))
        check(fence.current("tab" to "https://example.net/", true, true, true, true, expires, now))
        check(!fence.current(null, false, true, true, true, expires, now))
        check(!fence.current(null, true, true, true, true, expires, now)) // private / covered / missing page
        check(!fence.current("other" to page.second, true, true, true, true, expires, now))
        check(!fence.current(page, true, false, true, true, expires, now)) // Stop / changed account
        check(!fence.current(page, true, true, true, true, expires, expires))
        val permit = Permit(Mode.WATCH, session, null, null, 0L, expires)
        fun attach(commandSession: UUID?, claimSession: UUID?, window: Permit = permit): Work {
            val id = UUID.randomUUID()
            val device = UUID.randomUUID()
            val row = Queued(id, UUID.randomUUID(), device, UUID.randomUUID(), commandSession, UUID.randomUUID(),
                0L, 1L, 1, Kind.ATTACH, now, expires, "test")
            val claim = Claimed(id, device, claimSession, 1, Kind.ATTACH, now, expires, "test",
                JSONObject().put("attach_ref", "fixture-ref"))
            return Work(row, claim, window) { true }
        }
        check(CompanionWatchFence.attachWork(permit, attach(null, null)))
        check(!CompanionWatchFence.attachWork(permit, attach(session, null)))
        check(!CompanionWatchFence.attachWork(permit, attach(null, session)))
        check(!CompanionWatchFence.attachWork(permit, attach(null, null, Permit(Mode.DRIVE, session, null, null, 0, expires))))
    }

    private fun orderedEventsAndReceipt() {
        val events = mutableListOf<CompanionEvent>()
        val audit = mutableListOf<Pair<String, Boolean>>()
        val channel = CompanionLiveDelivery()
        channel.observe { events.add(it) }
        check(events.isEmpty())
        channel.confirmed("group", "tab", state)
        check(events.single() == CompanionEvent.Attachment("group", state))
        val execution = channel.execute(steps("say", "clear_marks", "say", "clear_marks"), { true },
            { phase, applied -> audit.add(phase to applied) }, { AutoCloseable {} })
        val say = events[1] as CompanionEvent.Say
        check(say.sessionId == session && say.turnCode == null && say.group == "group" &&
            JSONObject(say.stepJson).getString("text") == "Answer")
        val first = events[2] as CompanionEvent.ViewStep
        check(first.group == "group" && first.tabId == "tab" && first.attachmentVersion == 7L && first.sessionId == session)
        check(events.size == 3 && !execution.isDone)
        first.result("applied")
        check(events.size == 5 && events[3] is CompanionEvent.Say && !execution.isDone)
        first.result("refused:secure_field")
        (events[4] as CompanionEvent.ViewStep).result("applied")
        val outcome = execution.join()
        check(outcome.status() == "done")
        val rows = outcome.payload().getJSONArray("results")
        check(rows.length() == 4 && audit.size == 8)
        for (index in 0..3) {
            val row = rows.getJSONObject(index)
            check(row.length() == 2 && row.getInt("step_index") == index && row.getString("outcome") == "applied")
            check(audit[index * 2] == "ATTEMPT" to false && audit[index * 2 + 1] == "RESULT" to true)
        }
        channel.unobserve()
        val replay = mutableListOf<CompanionEvent>()
        channel.observe { replay.add(it) }
        check(replay.single() == CompanionEvent.Attachment("group", state))
        channel.end()
        channel.end()
        check(replay.size == 2 && replay.last() == CompanionEvent.Attachment("group", null, state))
    }

    private fun failureStopsSuffix() {
        val events = mutableListOf<CompanionEvent>()
        val channel = CompanionLiveDelivery()
        channel.observe { events.add(it) }
        channel.confirmed("group", "tab", state)
        val execution = channel.execute(steps("say", "clear_marks", "say"), { true }, { _, _ -> }, { AutoCloseable {} })
        (events.last() as CompanionEvent.ViewStep).result("refused:secure_field")
        val result = execution.join()
        val rows = result.payload().getJSONArray("results")
        check(events.size == 3 && rows.length() == 2 && result.status() == "refused")
        val row = rows.getJSONObject(1)
        check(row.getInt("step_index") == 1 && row.getString("outcome") == "refused" && row.getString("code") == "secure_field")
    }

    private fun missingAuditWithholdsReceipt() {
        val channel = CompanionLiveDelivery()
        val events = mutableListOf<CompanionEvent>()
        channel.observe { events.add(it) }
        channel.confirmed("group", "tab", state)
        val result = channel.execute(steps("clear_marks"), { true }, { _, _ ->
            error("Fixture journal unavailable")
        }, { AutoCloseable {} })
        check(result.isCompletedExceptionally && events.size == 1)
    }

    private fun expiryAndEndFenceLateResults() {
        for (reason in listOf("expiry", "stop", "policy")) {
            var permitted = true
            var timeout: Runnable? = null
            val channel = CompanionLiveDelivery()
            val events = mutableListOf<CompanionEvent>()
            channel.observe { events.add(it) }
            channel.confirmed("group", "tab", state)
            check(!channel.matches("other", state) && !channel.matches("group", state.copy(version = 6)))
            val audits = mutableListOf<Pair<String, Boolean>>()
            val execution = channel.execute(steps("clear_marks", "say"), { permitted }, { phase, applied -> audits.add(phase to applied) },
                { task -> timeout = task; AutoCloseable {} })
            val pending = events.last() as CompanionEvent.ViewStep
            when (reason) {
                "expiry" -> checkNotNull(timeout).run()
                "stop" -> channel.end()
                else -> { permitted = false; pending.result("applied") }
            }
            pending.result("applied")
            val result = execution.join()
            val rows = result.payload().getJSONArray("results")
            check(result.status() == "refused" && rows.length() == 1 && rows.getJSONObject(0).getString("outcome") == "refused")
            check(events.none { it is CompanionEvent.Say })
            check(audits == listOf("ATTEMPT" to false, "RESULT" to false))
            if (reason == "stop") check(!channel.matches("group", state) && events.last() == CompanionEvent.Attachment("group", null, state))
        }
    }
}
