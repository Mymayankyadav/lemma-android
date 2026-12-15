package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.securefill.BrowserActReceipt
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ScreenPoint
import org.lemma.browser.agent.ScreenshotRef
import org.lemma.browser.agent.StepChanges
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepResult
import java.util.UUID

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
        fixture.active = false
        check(fixture.execute(Kind.SCREENSHOT, JSONObject().put("marks", true)).payload().opt("code") == "owner_required")
        println("A36_DRIVE_RESULT_PASS")
    }
}
