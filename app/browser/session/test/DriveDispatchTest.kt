package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import java.net.URI
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.lemma.browser.agent.*
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest

/** Real installed authority fence, real B48 classifier and rules. Only guarded display/input is absent. */
object DriveDispatchTest {
    @JvmStatic fun main(args: Array<String>) {
        val defaults = RuleDefaults.bundled()
        val engine = RuleEngine(defaults, passkeyEnabled = true)
        val fixture = DriveCommandFixture(JSONObject())
        val page = URI("https://general.fixture.invalid/")
        val ref = ElementRef("12345:1", "e1")
        val local = StepTarget(ref, "button", "Show choices", "button", false, null, null,
            emptyList(), true, TargetRect(0f, 0f, 20f, 20f))
        val tap = DriveStep.PointTap(ScreenshotRef("s1"), ScreenPoint(7, 8), 1)
        val key = DriveStep.Key(DriveKey.ESCAPE, 1)
        val drag = DriveStep.PointDrag(tap.screenshot, tap.at, ScreenPoint(8, 9))
        val click = DriveStep.Click(ref)
        for (protocol in listOf(1, 2, 3)) {
            val work = fixture.work(Kind.ACT, JSONObject(), protocol)
            val fence = CommandRuleFence()
            val rules = fence.policy(engine, { origin, action ->
                DriveRuleInputs(RuleRequest(work.command().owner().toString(), work.command().device().toString(),
                    work.permit().session().toString(), defaults.revision, origin, action, Preset.STANDARD),
                    approvedInSetup = true)
            }, classifyTarget = ::classifyBrowserTarget)
            val legacy = DriveRulePolicy(engine, rules.rules, rules.expectedScriptWrite, rules.classifyTarget)
            val policy = fence.dispatchPolicy(legacy, rules)
            val invoked = mutableListOf<DriveStep>()
            val browser = object : DriveBrowser {
                override fun isAvailable() = true
                override fun tabs() = emptyList<DriveTab>()
                override fun prepare(step: DriveStep) = CompletableFuture.completedFuture<PreparedBrowserStep?>(
                    object : PreparedBrowserStep {
                        override val context = StepContext(step, "t1", page, target = local)
                    })
                override fun perform(step: PreparedBrowserStep, stillAuthorized: () -> Boolean): CompletableFuture<Boolean> {
                    check(stillAuthorized())
                    invoked += step.context.step
                    return CompletableFuture.completedFuture(true)
                }
                override fun cancelInput() = Unit
            }
            val admitted = object : GuardLease {
                override fun finish() = CompletableFuture.completedFuture(true)
                override fun cancel() = Unit
            }
            val scheduler = object : DriveScheduler {
                override fun nowMillis() = 0L
                override fun after(delayMillis: Long, action: () -> Unit): AutoCloseable {
                    if (delayMillis == 0L) dispatch(action)
                    return AutoCloseable {}
                }
                override fun dispatch(action: () -> Unit) = action()
            }
            val audit = mutableListOf<StepOutcome>()
            val runner = StepRunner(browser, policy, DriveGuard { CompletableFuture.completedFuture(admitted) },
                DriveAudit { audit += it.outcome }, scheduler)
            check(runner.giveBack())
            val batch = listOf<DriveStep>(click)
            val reply = fence.run(work, batch) { runner.run(batch) }
            check(reply.isDone && reply.join().single().outcome ==
                if (protocol == 3) StepOutcome.APPLIED else StepOutcome.BLOCKED)
            check(invoked == if (protocol == 3) batch else emptyList<DriveStep>())
            check(audit == listOf(reply.join().single().outcome))
            // Both visible controls are ordinary. Only the separate page review can see the order heading.
            for (before in listOf(true, false)) {
                invoked.clear()
                audit.clear()
                val second = DriveStep.Click(ElementRef("12345:1", "e2"))
                val pair = listOf(click, second)
                var reviews = 0
                val classified = classifiedDispatchFixture(browser, policy,
                    DriveGuard { CompletableFuture.completedFuture(admitted) }, DriveAudit { audit += it.outcome },
                    scheduler, page) { reviews++; before || invoked.isNotEmpty() }
                check(classified.giveBack())
                val results = fence.run(work, pair) {
                    fence.dispatchSteps(work, pair, runner::run) { actions, _ -> classified.run(actions) }
                }.join()
                if (protocol == 3) {
                    check(classified.state.mode == DriveMode.YOUR_TURN && classified.state.handOff?.prompt == "Place the order yourself")
                    if (before) {
                        check(reviews == 1 && invoked.isEmpty() && results.single().outcome == StepOutcome.YOUR_TURN)
                        check(audit == listOf(StepOutcome.YOUR_TURN))
                    } else {
                        check(reviews == 2 && invoked.single() === click && results.single().outcome == StepOutcome.APPLIED)
                        check(audit == listOf(StepOutcome.APPLIED, StepOutcome.YOUR_TURN))
                    }
                } else {
                    check(reviews == 0 && invoked.isEmpty() && results.single().outcome == StepOutcome.BLOCKED)
                }
            }
            if (protocol == 3) {
                val renewed = click.copy(target = ElementRef("12345:2", ref.ref))
                lateinit var late: (DriveStep, DriveStep) -> Boolean
                fence.run(work, batch) {
                    fence.dispatchSteps(work, batch, runner::run) { _, bind ->
                        late = bind
                        fun allowed(step: DriveStep) =
                            policy.evaluate(StepContext(step, "t1", page, target = local)) == StepPermission.Allow
                        check(!allowed(renewed))
                        check(!bind(click.copy(), renewed))
                        check(!bind(click, click))
                        check(!bind(click, click.copy(target = ElementRef("12345:2", "e3"))))
                        check(!bind(click, click.copy(target = ElementRef("98765:2", ref.ref))))
                        check(!bind(click, DriveStep.Type(renewed.target, "changed")))
                        check(bind(click, renewed))
                        check(allowed(renewed) && !allowed(click) && !allowed(renewed.copy()))
                        check(!bind(click, renewed.copy()))
                        // The first renewal can be dispatched, never used as authority to renew again.
                        check(!bind(renewed, renewed.copy(target = ElementRef("12345:3", ref.ref))))
                        check(allowed(renewed))
                        CompletableFuture.completedFuture(emptyList())
                    }
                }.join()
                check(!late(renewed, click))
                // Two clicks on the same control still have distinct, one-use command identities.
                val again = click.copy()
                val repeated = listOf(click, again)
                fence.run(work, repeated) {
                    fence.dispatchSteps(work, repeated, runner::run) { _, bind ->
                        check(!bind(click, again) && bind(click, renewed))
                        check(!bind(again, click) && !bind(again, renewed))
                        check(bind(again, renewed.copy()))
                        CompletableFuture.completedFuture(emptyList())
                    }
                }.join()
            }
            val steps = listOf(click, tap, key, drag)
            fence.run(work, steps) {
                fun evaluate(step: DriveStep, target: StepTarget = local, url: URI = page) =
                    policy.evaluate(StepContext(step, "t1", url, target.destination, target))
                for (step in steps) {
                    check(evaluate(step) == if (protocol == 3) StepPermission.Allow else StepPermission.Block)
                }
                if (protocol == 3) {
                    check(evaluate(tap.copy()) == StepPermission.Block)
                    check(evaluate(tap, local.copy(previewComplete = false)) == StepPermission.Block)
                    check(evaluate(tap, url = URI("https://example.invalid/")) == StepPermission.Block)
                    check(evaluate(tap, local.copy(name = "Pay now")) is StepPermission.YourTurn)
                    check(evaluate(key, local.copy(frameOrigin = "https://js.stripe.com")) is StepPermission.YourTurn)
                    check(evaluate(drag, local.copy(sensitive = true)) is StepPermission.YourTurn)
                    check(evaluate(click, local.copy(type = "file")) == StepPermission.Block)
                    fixture.active = false
                    check(evaluate(tap) == StepPermission.Block)
                }
                CompletableFuture.completedFuture(Unit)
            }.join()
        }
        println("A36_GUARDED_DISPATCH_PASS")
    }
}
