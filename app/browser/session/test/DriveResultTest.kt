package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.securefill.BrowserActReceipt
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.MappedPage
import org.lemma.browser.agent.PageRead
import org.lemma.browser.agent.ScreenPoint
import org.lemma.browser.agent.ScreenshotRef
import org.lemma.browser.agent.StepChanges
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepResult
import java.util.UUID
import java.util.concurrent.CompletableFuture

object DriveResultTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val fixture = DriveCommandFixture(JSONObject().put("tab", "t1").put("url", "https://example.invalid/")
            .put("untrusted", true).put("title", "Route"))
        check(fixture.execute(Kind.SCREENSHOT, JSONObject().put("marks", true)).payload().opt("code") == "unavailable")
        check(fixture.request.screenshot && fixture.request.marks)
        val session = UUID.randomUUID()
        val shot = DriveScreenshotUpload.Shot(session, "t1", "s1", 100, 200)
        val edge = ScreenPoint(99, 199)
        val past = ScreenPoint(100, 199)
        val tap = DriveStep.PointTap(ScreenshotRef("s1"), edge, 1)
        fun valid(step: DriveStep) = DriveScreenshotUpload.validPoint(shot, session, "t1", step)
        check(valid(tap) && !valid(tap.copy(at = past)))
        check(!valid(tap.copy(screenshot = ScreenshotRef("s2"))))
        check(!valid(DriveStep.PointScroll(tap.screenshot, ScreenPoint(0, 200), 0, 10)))
        check(!valid(DriveStep.PointDrag(tap.screenshot, edge, past)))
        check(!valid(DriveStep.PointDrag(tap.screenshot, past, edge)))
        check(!DriveScreenshotUpload.validPoint(null, session, "t1", tap))
        check(!DriveScreenshotUpload.validPoint(shot, UUID.randomUUID(), "t1", tap))
        check(!DriveScreenshotUpload.validPoint(shot, session, "t2", tap))

        val batch = JSONObject().put("steps", JSONArray().put(JSONObject().put("kind", "wait").put("ms", 400)))
        val result = fixture.execute(Kind.ACT, batch).payload()
        check(result.getJSONObject("page").getString("title") == "Route")
        val wait = DriveStep.Wait(400)
        fun receipt(version: Int, outcome: StepOutcome, code: String? = null) =
            BrowserActReceipt(fixture.work(Kind.ACT, batch, version), listOf(wait)).outcome(
                listOf(StepResult(wait.kind, outcome, changed = StepChanges(false, true, true), settled = true, code = code)))
        for (v in listOf(1, 2)) {
            val row = receipt(v, StepOutcome.APPLIED).payload().getJSONArray("results").getJSONObject(0)
            check(row.length() == 2 && row.getString("outcome") == "applied")
        }
        val row = receipt(3, StepOutcome.APPLIED).payload().getJSONArray("results").getJSONObject(0)
        check(row.getBoolean("settled") && row.getJSONObject("changed").getBoolean("title"))
        check(!row.getJSONObject("changed").getBoolean("url") && row.getJSONObject("changed").getBoolean("content"))
        val refusal = receipt(3, StepOutcome.BLOCKED, "stale_screenshot")
        check(refusal.status() == "refused")
        check(refusal.payload().getJSONArray("results").getJSONObject(0).opt("code") == "stale_screenshot")
        val paused = receipt(3, StepOutcome.YOUR_TURN, "human_check")
        check(paused.status() == "paused")
        check(paused.payload().getJSONArray("results").getJSONObject(0).opt("code") == "human_check")
        for (failure in ReadFailure.entries) completedEffectSurvivesMissingPage(failure)
        fixture.active = false
        check(fixture.execute(Kind.SCREENSHOT, JSONObject().put("marks", true)).payload().opt("code") == "owner_required")
        println("A36_DRIVE_RESULT_PASS")
    }

    private enum class ReadFailure { ASYNC, SYNC, INVALID, PAUSED }

    private fun completedEffectSurvivesMissingPage(failure: ReadFailure) {
        val fixture = DriveCommandFixture(JSONObject())
        val batch = JSONObject().put("steps", JSONArray().put(JSONObject().put("kind", "back")))
        var dispatches = 0
        var reads = 0
        val seat = object : GeckoKitCommands.Seat by fixture {
            override fun run(work: Work, steps: List<DriveStep>): CompletableFuture<Outcome> {
                dispatches++
                val step = steps.single()
                check(step == DriveStep.Back)
                val result = StepResult(step.kind, StepOutcome.APPLIED,
                    changed = StepChanges(true, false, true), settled = true)
                val receipt = BrowserActReceipt(work, steps).outcome(listOf(result))
                if (failure == ReadFailure.PAUSED) fixture.active = false
                return CompletableFuture.completedFuture(receipt)
            }

            override fun read(work: Work, request: PageRead): CompletableFuture<MappedPage> {
                reads++
                check(dispatches == 1 && !request.publish)
                return when (failure) {
                    ReadFailure.ASYNC -> CompletableFuture<MappedPage>().apply {
                        completeExceptionally(IllegalStateException("Map no longer available"))
                    }
                    ReadFailure.SYNC -> error("Seat unavailable")
                    ReadFailure.INVALID -> CompletableFuture.completedFuture(MappedPage(
                        JSONObject().put("untrusted", true).put("url", "https://example.invalid/")))
                    ReadFailure.PAUSED -> error("A parked seat must never be read")
                }
            }
        }
        val commands = GeckoKitCommands({ seat }, {}, null) { false }
        val reply = commands.execute(fixture.work(Kind.ACT, batch)).join()
        check(dispatches == 1 && reads == if (failure == ReadFailure.PAUSED) 0 else 1)
        check(reply.status() == "paused" && !reply.payload().has("page"))
        val rows = reply.payload().getJSONArray("results")
        val row = rows.getJSONObject(0)
        check(rows.length() == 1 && row.getInt("step_index") == 0 && row.getString("outcome") == "applied")
        check(row.getBoolean("settled") && !row.has("code"))
        val changed = row.getJSONObject("changed")
        check(changed.getBoolean("url") && !changed.getBoolean("title") && changed.getBoolean("content"))
    }
}
