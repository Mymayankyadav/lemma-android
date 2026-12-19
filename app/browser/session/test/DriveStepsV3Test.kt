package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.securefill.BrowserActReceipt
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveKey
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.ScreenPoint
import org.lemma.browser.agent.ScreenshotRef
import org.lemma.browser.agent.ScrollDirection
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepResult
import org.lemma.browser.securefill.FillKind
import java.net.URI
import java.util.concurrent.CompletableFuture

object DriveStepsV3Test {
    private fun element(ref: String) = ElementRef("123-456:1", ref)
    private val snapshot = mapOf(
        "e1" to DriveStepsV3.Target(element("e1"), "link", emptySet(), null),
        "e2" to DriveStepsV3.Target(element("e2"), "field", emptySet(), null),
        "e3" to DriveStepsV3.Target(element("e3"), "select", setOf("e4"), null),
        "e5" to DriveStepsV3.Target(element("e5"), "checkbox", emptySet(), null),
        "e6" to DriveStepsV3.Target(element("e6"), "field", emptySet(), "password"),
        "e7" to DriveStepsV3.Target(element("e7"), "field", emptySet(), "code"),
    )
    private fun step(kind: String, vararg fields: Pair<String, Any>): JSONObject =
        JSONObject().put("kind", kind).also { json -> fields.forEach { (key, value) -> json.put(key, value) } }
    private fun parse(json: JSONObject) = DriveStepsV3.parse(json, snapshot::get)
    private fun batch(vararg steps: JSONObject) = DriveStepsV3.parseBatch(JSONArray(steps.toList()), snapshot::get)
    private fun invalid(json: JSONObject) {
        val failure = runCatching { parse(json) }.exceptionOrNull()
        check(failure is IllegalArgumentException || failure is org.json.JSONException) { "Accepted invalid step: $json" }
        check(failure !is DriveStepsV3.UnsupportedStep && failure !is DriveStepsV3.StaleRef)
    }
    private fun badField(json: JSONObject, key: String, vararg values: Any) {
        for (value in values) invalid(JSONObject(json.toString()).put(key, value))
    }

    private fun legacyCommand(protocol: Int) {
        val fixture = DriveCommandFixture(JSONObject("""{
            "id":"123-456:1","untrusted":true,"elements":[
                {"ref":"e1","role":"link","name":"Menu"},
                {"ref":"e2","role":"textbox","name":"City"},
                {"ref":"e3","role":"combobox","name":"Language","options":[{"ref":"e4","name":"English"}]},
                {"ref":"e5","role":"button","name":"Next"}
            ]}"""))
        var dispatched = 0
        val seat = object : GeckoKitCommands.Seat by fixture {
            override fun run(work: Work, steps: List<DriveStep>): CompletableFuture<Outcome> {
                dispatched++
                check(steps == listOf(
                    DriveStep.Click(element("e1")), DriveStep.Type(element("e2"), "Pune"),
                    DriveStep.Select(element("e3"), element("e4")), DriveStep.Click(element("e5")),
                    DriveStep.Scroll(ScrollDirection.DOWN, 2),
                ))
                val result = BrowserActReceipt(work, steps).outcome(steps.map { StepResult(it.kind, StepOutcome.APPLIED) })
                return CompletableFuture.completedFuture(result)
            }
        }
        val commands = GeckoKitCommands({ seat }, {}, null) { false }
        fun execute(kind: Kind, args: JSONObject) = commands.execute(fixture.work(kind, args, protocol)).join()
        val document = execute(Kind.SNAPSHOT, JSONObject()).payload().getJSONObject("document")
        check(document.length() == 4 && document.getJSONArray("targets").length() == 4)
        val args = JSONObject().put("snapshot_ref", document.getString("snapshot_ref"))
        val future = execute(Kind.ACT, args.put("steps", JSONArray().put(step("reload"))))
        check(future.status() == "refused" && future.payload().getString("code") == "invalid_request" && dispatched == 0)
        args.put("steps", JSONArray()
            .put(step("navigate", "target_ref" to "e1", "rule_ref" to "r1"))
            .put(step("fill_text", "target_ref" to "e2", "text" to "Pune"))
            .put(step("select", "target_ref" to "e3", "option_ref" to "e4"))
            .put(step("click", "target_ref" to "e5"))
            .put(step("scroll", "direction" to "down", "viewport_steps" to 2)))
        val expected = JSONObject().put("kind", "steps").put("results", JSONArray((0..4).map {
            JSONObject().put("step_index", it).put("outcome", "applied")
        }))
        val result = execute(Kind.ACT, args)
        check(result.status() == "done" && result.payload().toString() == expected.toString())
        check(execute(Kind.ACT, args).status() == "stale_ref" && dispatched == 1)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val navigate = step("navigate", "target_ref" to "e1")
        val click = step("click", "target_ref" to "e1")
        val fill = step("fill_text", "target_ref" to "e2", "text" to "abc")
        val select = step("select", "target_ref" to "e3", "option_ref" to "e4")
        val checkStep = step("check", "target_ref" to "e5", "checked" to true)
        val scroll = step("scroll", "direction" to "down", "viewport_steps" to 3)
        val go = step("go", "url" to "https://example.invalid/path")
        val open = step("tab_open", "url" to "http://example.invalid")
        val switch = step("tab_switch", "tab" to "t5")
        val close = step("tab_close", "tab" to "t1")
        val key = step("key", "key" to "Enter", "repeat" to 10)
        val focused = step("type_focused", "text" to "x".repeat(300))
        val wait = step("wait", "ms" to 5000)
        val tap = step("tap", "screenshot" to "s9999999999", "x" to 0, "y" to 4096, "count" to 2)
        val drag = step("drag", "screenshot" to "s1", "from_x" to 0, "from_y" to 1, "to_x" to 4096, "to_y" to 4096)
        val scrollAt = step("scroll_at", "screenshot" to "s1", "x" to 2, "y" to 3, "dx" to -4096, "dy" to 4096)
        val password = step("secure_fill", "target_ref" to "e6", "fill_kind" to "password")
        val code = step("secure_fill", "target_ref" to "e7", "fill_kind" to "code")

        val expected = listOf(
            navigate to DriveStep.Click(element("e1")), click to DriveStep.Click(element("e1")),
            fill to DriveStep.Type(element("e2"), "abc"), select to DriveStep.Select(element("e3"), element("e4")),
            checkStep to DriveStep.Check(element("e5"), true),
            scroll to DriveStep.Scroll(ScrollDirection.DOWN, 3),
            go to DriveStep.Navigate(URI("https://example.invalid/path")),
            open to DriveStep.OpenTab(URI("http://example.invalid")),
            step("back") to DriveStep.Back, step("forward") to DriveStep.Forward, step("reload") to DriveStep.Reload,
            switch to DriveStep.SwitchTab("t5"), close to DriveStep.CloseTab("t1"),
            key to DriveStep.Key(DriveKey.ENTER, 10), focused to DriveStep.TypeFocused("x".repeat(300)),
            wait to DriveStep.Wait(5000), tap to DriveStep.PointTap(ScreenshotRef("s9999999999"), ScreenPoint(0, 4096), 2),
            drag to DriveStep.PointDrag(ScreenshotRef("s1"), ScreenPoint(0, 1), ScreenPoint(4096, 4096)),
            scrollAt to DriveStep.PointScroll(ScreenshotRef("s1"), ScreenPoint(2, 3), -4096, 4096),
            password to DriveStep.SecureFill(element("e6"), FillKind.PASSWORD),
            code to DriveStep.SecureFill(element("e7"), FillKind.CODE),
        )
        expected.forEach { (json, typed) -> check(parse(json) == typed) { "Wrong step: $json" } }
        DriveKey.entries.forEach { allowed ->
            check(parse(step("key", "key" to allowed.wireName)) == DriveStep.Key(allowed, 1))
        }

        // Each numeric limit, strict JSON types, extra keys and unsafe targets.
        badField(go, "url", "file:///tmp/a", "javascript:alert(1)", "https://", "https://example.invalid/" + "x".repeat(2048))
        badField(open, "url", "ftp://example.invalid", "https://owner@example.invalid")
        badField(switch, "tab", "t0", "t6", "t01")
        badField(close, "tab", "t6")
        badField(key, "key", "Ctrl+L", "enter")
        badField(key, "repeat", 0, 11, 1.5, "1")
        badField(fill, "text", "", "x".repeat(301), "a\nb", "\u007f")
        badField(focused, "text", "", "x".repeat(301), "\u0000")
        badField(wait, "ms", 99, 5001)
        badField(scroll, "direction", "left")
        badField(scroll, "viewport_steps", 0, 4)
        badField(tap, "screenshot", "s0", "s10000000000", "s01", 1)
        badField(tap, "x", -1, 4097, 1.25)
        badField(tap, "y", -1, 4097)
        badField(tap, "count", 0, 3)
        for (field in listOf("from_x", "from_y", "to_x", "to_y")) badField(drag, field, -1, 4097)
        badField(scrollAt, "x", -1, 4097)
        badField(scrollAt, "y", -1, 4097)
        badField(scrollAt, "dx", -4097, 4097)
        badField(scrollAt, "dy", -4097, 4097)
        invalid(JSONObject(scrollAt.toString()).put("dx", 0).put("dy", 0))
        badField(checkStep, "checked", "true", 1)
        badField(checkStep, "target_ref", "e1")
        badField(navigate, "target_ref", "e2")
        badField(click, "target_ref", "e6", "bad")
        badField(fill, "target_ref", "e6")
        badField(password, "fill_kind", "code", "card")
        badField(select, "option_ref", "e9")
        for (kind in listOf("back", "forward", "reload")) invalid(step(kind, "url" to "https://example.invalid"))
        check(parse(step("wait", "ms" to 100)) == DriveStep.Wait(100))
        check(parse(step("check", "target_ref" to "e5", "checked" to false)) == DriveStep.Check(element("e5"), false))

        check(batch(click, tap, key, focused, wait).size == 5)
        check(runCatching { batch(tap, drag) }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { batch(tap, click) }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { batch() }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { batch(click, click, click, click, click, click) }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { batch(step("future_step")) }.exceptionOrNull() is DriveStepsV3.UnsupportedStep)
        check(runCatching { batch(step("click", "target_ref" to "e99"), step("future_step")) }
            .exceptionOrNull() is DriveStepsV3.UnsupportedStep)
        check(runCatching { parse(step("click", "target_ref" to "e99")) }.exceptionOrNull() is DriveStepsV3.StaleRef)
        legacyCommand(1)
        legacyCommand(2)
        println("A36_DRIVE_STEPS_V3_PASS")
    }
}
