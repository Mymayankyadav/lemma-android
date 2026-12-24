package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Claimed
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Queued
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import io.github.mymayankyadav.lemma.gateway.FixtureDriveImage
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveMode
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.approvals.DriveSetupPreset
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.LemmaTokens
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.guard.RequestRoute
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * A separate am instrument invocation owns its disposable GeckoRuntime. No live account, network
 * command queue, alternate input route or page-side driver. Only the two HTTPS fixture origins
 * are supplied to the command fence. The driver sees v3 documents and masked screenshots only.
 */
class A36HardSitesInstrumentation : Instrumentation() {
    class FixtureActivity : Activity()

    private val scenes = listOf("div", "shadow", "booking", "canvas", "slider", "search", "cookies", "nested", "infinite")
    private val owner = UUID.randomUUID()
    private val phone = UUID.randomUUID()
    private val key = UUID.randomUUID()
    private val permit = Permit(Mode.DRIVE, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1,
        Instant.now().plusSeconds(600))
    private lateinit var activity: Activity
    private lateinit var commands: GeckoKitCommands
    @Volatile private var mode = DriveMode.STOPPED
    @Volatile private var failed = false
    @Volatile private var loaded: String? = null
    private val log = StringBuilder()
    private var scene = ""

    // A neutral control reveals a page-level review. The next control stays ordinary and visible.
    private val reviewFixture = """
        if (scene === 'handoff') {
          main.innerHTML = '<button type="button">Show details</button> <button type="button">Next route</button>';
          main.firstElementChild.onclick = () => {
            document.querySelector('h1').textContent = 'Review your order';
          };
          main.lastElementChild.onclick = () => {
            document.querySelector('#ready').textContent = 'Unexpected second effect';
          };
          document.querySelector('#ready').textContent = 'Waiting for details';
          // The guard blocks this image. The `go` that opened the page still counts as done.
          document.body.insertAdjacentHTML('beforeend', '<p style="overflow:hidden"><img alt="" src="/photo.png"></p>');
        }
        // The same blocked image without a box that clips it.
        if (scene === 'picture') {
          main.innerHTML = '<p>Harbour picture page</p><button type="button">Show details</button>';
          document.body.insertAdjacentHTML('beforeend', '<img alt="" src="/photo.png">');
        }
    """

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val code = try {
            check(targetContext.packageName == "io.github.mymayankyadav.lemma.browser.test")
            activity = startActivitySync(Intent(targetContext, FixtureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await("window focus") { ui { activity.hasWindowFocus() } }
            fun asset(name: String) = context.assets.open("a36-hard/$name").bufferedReader().use { it.readText() }
            OwnerLinkLoopback(activity.cacheDir, { destination ->
                asset("index.html").replace("<script src=\"site.js\"></script>",
                    "<meta name=\"booking-origin\" content=\"$destination\"><script>" + asset("site.js") + reviewFixture + "</script>")
            }, asset("booking.html"), host = OwnerLinkHost.HARD_SITES).use(::walk)
            log.appendLine("A36_HARD_SITES_PASS")
            Activity.RESULT_OK
        } catch (failure: Throwable) {
            log.appendLine("A36_HARD_SITES_FAIL $scene " + Log.getStackTraceString(failure))
            Activity.RESULT_CANCELED
        } finally {
            if (::activity.isInitialized) ui { activity.finish() }
        }
        result.putString(REPORT_KEY_STREAMRESULT, log.toString())
        finish(code, result)
    }

    private fun walk(http: OwnerLinkLoopback) {
        val from = checkNotNull(SessionPage.origin(http.source))
        val child = checkNotNull(SessionPage.origin(http.destination))
        check(from != child)
        // Assign the bundled general-site policy to the ephemeral origins. Keep every class,
        // group and preset decision, including Ask for edits and the legacy sensitive-field fence.
        val bundled = checkNotNull(RuleDefaults::class.java.getResourceAsStream("/site-rules.defaults.yaml"))
            .bufferedReader().use { it.readText() }
        val defaults = RuleDefaults.parse(bundled.replace("  https://general.fixture.invalid: general",
            "  ${from.value}: general\n  ${child.value}: general"))
        val engine = RuleEngine(defaults, passkeyEnabled = true)
        fun inputs(origin: Origin, action: ActionClass): DriveRuleInputs? {
            if (origin != from && origin != child) return null
            return DriveRuleInputs(RuleRequest(owner.toString(), phone.toString(), permit.session().toString(),
                defaults.revision, origin, action, Preset.STANDARD), approvedInSetup = true)
        }
        fun visible() = !failed && activity.hasWindowFocus() && Instant.now() < permit.ends()
        InstalledRuleEvaluation.bind(engine, { rules, request, site, session, relaxation, _ ->
            rules.evaluate(request, site, session, relaxation)
        }, { false }, ::visible)
        InstalledRuleEvaluation.bindOriginInputs(engine, ::inputs)
        // The booking scene shows one frame from the second origin. The guard admits exactly that address.
        val policy = DrivePolicy(engine, checkNotNull(inputs(from, ActionClass.READ)).request,
            safeRequests = listOf(RequestRoute("GET", http.destination.toASCIIString())))
        val runtime = ui {
            GeckoRuntime.create(activity.applicationContext, GeckoRuntimeSettings.Builder()
                .arguments(arrayOf("-profile", http.profile.absolutePath)).build())
        }
        try {
            val first = URI.create("${http.source}?scene=div")
            val guarded = ui {
                InstalledDriveRuntime.openForFixture(activity, runtime, policy, NetworkAudit {}, ::visible,
                    { failed = true }, first)
            }.get(30, TimeUnit.SECONDS)
            try {
                val seat = ui {
                    val seat = GeckoKitSeat(activity, runtime, guarded.pageMap, first, LemmaTokens.warmPaper, engine,
                        ::inputs, ::classifyBrowserTarget, guarded.driveGuard, {},
                        { uri -> SessionPage.origin(uri) in listOf(from, child) }, { false }, { _, session ->
                            val progress = checkNotNull(session.progressDelegate)
                            session.progressDelegate = object : GeckoSession.ProgressDelegate by progress {
                                private var address: String? = null
                                override fun onPageStart(session: GeckoSession, url: String) {
                                    progress.onPageStart(session, url)
                                    loaded = null
                                    address = url
                                }
                                override fun onPageStop(session: GeckoSession, success: Boolean) {
                                    progress.onPageStop(session, success)
                                    if (success) loaded = address
                                }
                            }
                        }, { failed = true })
                    seat.observeState({ mode = it.mode }, {}, {})
                    activity.setContentView(seat.view)
                    val preset = DriveSetupPreset("standard", "Standard", emptyList())
                    seat.showSetup(DriveSetupRequest("Fixture", from.value, "Test trail guide controls",
                        listOf(preset), preset.id, 15)) { true }
                    seat
                }
                try {
                    commands = GeckoKitCommands({ seat }, { failed = true }, null) { false }
                    await("Owner Start") { ui { button(activity.window.decorView, "Start")?.performClick() == true } }
                    await("active Drive") { mode == DriveMode.DRIVING }
                    for (name in scenes) {
                        scene = name
                        if (name != "div") act(step("go").put("url", "${http.source}?scene=$name"))
                        await("Gecko page load") { loaded == "${http.source}?scene=$name" }
                        val ready = waitForText("A36-READY-$scene")
                        check(!contains(ready, "A36-DONE-$scene")) { "Effect present before action" }
                        log.appendLine("A36-READY-$scene")
                        exercise(ready)
                        waitForText("A36-DONE-$scene")
                        check(!failed && mode == DriveMode.DRIVING)
                        log.appendLine("A36-DONE-$scene")
                    }
                    check(http.destinationRequests.get() > 0)
                    scene = "semantics"
                    act(step("go").put("url", "${http.source}?scene=$scene"))
                    await("Gecko semantics page load") { loaded == "${http.source}?scene=$scene" }
                    val mapped = waitForText("A36-READY-$scene", "page")
                    mapped.requireText("h1", "Varnholt field trips")
                    mapped.requireText("caption", "Harbour hours")
                    mapped.requireText("td", "North pier")
                    mapped.requireText("td", "Morning")
                    mapped.requireText("caption", "Route overview")
                    mapped.requireText("label", "Reservation code")
                    mapped.requireText("label", "Route number")
                    mapped.requireText("label", "Return trip")
                    check(mapped.entries("targets").count { it.getString("kind") == "checkbox" } == 1)
                    check(!contains(mapped, "FixturePlain721"))
                    val masked = mapped.entries("targets").single {
                        it.getString("kind") == "field" && it.optString("label") != "Route number"
                    }
                    check(!masked.has("value") && !mapped.toString().contains("FixtureMasked976"))
                    log.appendLine("A36-SEMANTICS-PASS")
                    // Before the handoff: that scene leaves an order review open, and the Kit judges a `go` on the open page.
                    checkBlockedPicture(http.source)
                    checkPageHandoff(http.source)
                } finally {
                    ui { seat.close() }
                }
            } finally {
                ui { guarded.close() }
            }
        } finally {
            ui { runtime.shutdown() }
            InstalledRuleEvaluation.unbind(engine)
        }
    }

    private fun exercise(ready: JSONObject) {
        when (scene) {
            "div" -> click("Garden route")
            "shadow" -> click("Show timetable")
            "booking" -> {
                waitForText("Ferry timetable").requireText("h2", "Ferry timetable")
                click("Choose North dock", child = true)
            }
            "cookies" -> click("Reject optional cookies")
            "canvas" -> visual("tap") { step, box ->
                step.put("x", box.centerX()).put("y", box.centerY()).put("count", 1)
            }
            "slider" -> visual("drag") { step, box ->
                step.put("from_x", box.left + box.width() / 10).put("from_y", box.centerY())
                    .put("to_x", box.right - box.width() / 10).put("to_y", box.centerY())
            }
            "search" -> {
                val field = ready.entries("targets").single { it.getString("kind") == "field" }
                act(step("fill_text").put("target_ref", field.getString("target_ref")).put("text", "waterfall"),
                    step("key").put("key", "Enter"), document = ready)
            }
            "nested" -> {
                visual("scroll_at") { step, box ->
                    step.put("x", box.centerX()).put("y", box.centerY()).put("dx", 0).put("dy", 400)
                }
                click("Show last stop")
            }
            "infinite" -> {
                for (i in 1..12) {
                    act(step("scroll").put("direction", "down").put("viewport_steps", 1), v3Wait())
                    if (contains(snapshot(), "A36-DONE-infinite")) break
                }
            }
            else -> error("Unknown scene")
        }
    }

    private fun checkPageHandoff(source: URI) {
        scene = "handoff"
        act(step("go").put("url", "$source?scene=$scene"))
        await("handoff fixture") { loaded == "$source?scene=$scene" }
        val initial = waitForText("Waiting for details")
        check(!contains(initial, "Review your order"))
        fun attempt(document: JSONObject, vararg labels: String): JSONObject {
            val steps = JSONArray()
            for (label in labels) {
                val target = document.entries("targets").single {
                    it.getString("where") == "in_view" && it.optString("label") == label
                }
                steps.put(step("click").put("target_ref", target.getString("target_ref")))
            }
            steps.put(v3Wait())
            val result = dispatch(Kind.ACT, JSONObject().put("snapshot_ref", document.getString("snapshot_ref"))
                .put("steps", steps))
            check(mode == DriveMode.YOUR_TURN && result.status() == "paused" && !result.payload().has("page"))
            return result.payload().entries("results").single().also { check(it.getInt("step_index") == 0) }
        }
        fun returnToReview(): JSONObject {
            await("Owner gives back after review") {
                ui { button(activity.window.decorView, "Give back to Fixture")?.performClick() == true }
            }
            await("resumed Drive") { mode == DriveMode.DRIVING }
            return waitForText("Review your order").also {
                check(contains(it, "Waiting for details") && !contains(it, "Unexpected second effect"))
            }
        }
        val applied = attempt(initial, "Show details", "Next route")
        check(applied.getString("outcome") == "applied" && !applied.has("code"))
        check(applied.has("changed") && applied.has("settled"))
        val blocked = attempt(returnToReview(), "Next route")
        check(blocked.getString("outcome") == "paused" && blocked.getString("code") == "owner_required")
        returnToReview()
        log.appendLine("Classified page review passed before input and between actions")
    }

    /**
     * A blocked image must not turn the `go` into a refusal. The Kit may withhold the labels of such a page or
     * publish them, but never some of them. The log names which one it was. See docs/current/A56.md.
     */
    private fun checkBlockedPicture(source: URI) {
        scene = "picture"
        act(step("go").put("url", "$source?scene=$scene"))
        await("picture page load") { loaded == "$source?scene=$scene" }
        val page = snapshot("page")
        val button = page.entries("targets").single { it.getString("kind") == "button" }
        val published = listOf(contains(page, "Varnholt field trips"), contains(page, "Harbour picture page"),
            button.optString("label") == "Show details")
        check(published.distinct().size == 1) { "Partly published page $published" }
        check(!failed && mode == DriveMode.DRIVING)
        log.appendLine("Blocked picture page opened, labels " + if (published.first()) "published" else "withheld")
    }

    private fun click(label: String, child: Boolean = false) {
        lateinit var document: JSONObject
        var target: JSONObject? = null
        await("visible $label") {
            document = snapshot()
            target = document.entries("targets").singleOrNull {
                it.optString("label") == label && it.getString("where") == "in_view"
            }
            target != null
        }
        val control = checkNotNull(target)
        if (child) check(control.getString("frame") != SessionPage.origin(URI.create(document.getString("url")))?.value)
        act(step("click").put("target_ref", control.getString("target_ref")), v3Wait(), document = document)
    }

    /** Locate the control in the same masked JPEG used for the point step. */
    private fun visual(kind: String, position: (JSONObject, Rect) -> JSONObject) {
        val image = execute(Kind.SCREENSHOT, JSONObject().put("marks", false))
        val metadata = image.payload().getJSONObject("screenshot")
        val jpeg = FixtureDriveImage.bytes(image)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
        val box = Rect()
        try {
            check(bitmap.width == metadata.getInt("width") && bitmap.height == metadata.getInt("height"))
            // The Kit paints canvases and range inputs solid grey before encoding. Only the
            // nested scroller stays green. Require wide runs to exclude text and the mask witness.
            val covered = scene == "canvas" || scene == "slider"
            for (y in 0 until bitmap.height step 2) {
                var start = 0
                for (x in 0 until bitmap.width step 2) {
                    val color = bitmap.getPixel(x, y)
                    val matches = if (covered) {
                        Color.red(color) in 100..116 && Color.green(color) in 100..116 && Color.blue(color) in 100..116
                    } else {
                        Color.red(color) in 8..48 && Color.green(color) in 70..109 && Color.blue(color) in 53..92
                    }
                    if (!matches) start = x + 2
                    else if (x + 1 - start > bitmap.width / 3) box.union(start, y, x + 1, y + 1)
                }
            }
            check(box.width() > bitmap.width / 3 && box.height() > 12) { "Missing visual control for $scene" }
        } finally {
            bitmap.recycle()
            jpeg.fill(0)
        }
        act(position(step(kind).put("screenshot", metadata.getString("id")), box))
    }

    // Match the public walk's mixed batches. This is a guarded step inside the same ACT.
    private fun v3Wait() = step("wait").put("ms", 100)

    private fun step(kind: String) = JSONObject().put("kind", kind)

    private fun act(vararg steps: JSONObject, document: JSONObject? = null) {
        val args = JSONObject().put("steps", JSONArray(steps.toList()))
        if (document != null) args.put("snapshot_ref", document.getString("snapshot_ref"))
        awaitPromptMainThread()
        val payload = execute(Kind.ACT, args).payload()
        val rows = payload.entries("results")
        check(rows.size == steps.size && rows.all { it.getString("outcome") == "applied" }) { "Interrupted $scene" }
        check(payload.has("page"))
    }

    private fun snapshot(scope: String = "viewport") = execute(Kind.SNAPSHOT, JSONObject().put("scope", scope).put("from", 0))
        .payload().getJSONObject("document")

    private fun JSONObject.requireText(tag: String, value: String) {
        check(entries("text").any { it.getString("t") == tag && it.getString("s") == value }) {
            "Missing guarded <$tag> entry for $value"
        }
    }

    private fun contains(document: JSONObject, text: String) = document.entries("text").any { it.getString("s").contains(text) }

    private fun JSONObject.entries(key: String): List<JSONObject> {
        val array = getJSONArray(key)
        return List(array.length()) { array.getJSONObject(it) }
    }

    private fun waitForText(text: String, scope: String = "viewport"): JSONObject {
        lateinit var document: JSONObject
        await(text) {
            document = snapshot(scope)
            contains(document, text)
        }
        return document
    }

    private fun execute(kind: Kind, args: JSONObject): Outcome {
        val answer = dispatch(kind, args)
        check(answer.status() == "done") { "$scene $kind ${answer.status()} ${answer.payload()}" }
        return answer
    }

    private fun dispatch(kind: Kind, args: JSONObject): Outcome {
        val issued = Instant.now()
        val nonce = UUID.randomUUID().toString()
        val command = Queued(UUID.randomUUID(), owner, phone, key, permit.session(), permit.grant(),
            1, 1, 3, kind, issued, permit.ends(), nonce)
        val claim = Claimed(command.id(), phone, permit.session(), 3, kind, issued, permit.ends(), nonce, args)
        val work = Work(command, claim, permit) { !failed && (mode == DriveMode.DRIVING || mode == DriveMode.WAITING_FOR_YOU) && Instant.now() < permit.ends() }
        val response = ui { commands.execute(work) }
        // Answer only the fixture's native edit prompt. Never tap a webpage or bypass a refusal.
        if (kind == Kind.ACT && (scene == "slider" || scene == "search")) {
            await("edit decision") {
                if (!response.isDone) ui { button(activity.window.decorView, "Allow once")?.performClick() }
                response.isDone
            }
        }
        return response.get(20, TimeUnit.SECONDS)
    }

    private fun button(view: View, label: String): Button? {
        if (view is Button && view.isShown && view.isEnabled && view.text.toString() == label) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) button(view.getChildAt(i), label)?.let { return it }
        return null
    }

    private fun <T> ui(block: () -> T): T {
        val task = FutureTask { block() }
        runOnMainSync(task)
        return task.get()
    }

    /** The Kit cancels a press that the main thread holds too long, so begin only while that thread answers at once. */
    private fun awaitPromptMainThread() {
        var prompt = 0
        await("a prompt main thread") {
            val asked = SystemClock.elapsedRealtime()
            ui {}
            prompt = if (SystemClock.elapsedRealtime() - asked < 50) prompt + 1 else 0
            prompt == 3
        }
    }

    private fun await(label: String, until: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 20_000
        while (!until()) {
            check(!failed && SystemClock.elapsedRealtime() < end) { "Timed out waiting for $label" }
            SystemClock.sleep(160)
        }
    }
}
