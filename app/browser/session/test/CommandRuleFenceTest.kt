package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Claimed
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Queued
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.json.JSONObject
import org.lemma.browser.agent.ApprovalRequest
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveApprovalMetadata
import org.lemma.browser.agent.DriveBrowser
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.agent.DriveScheduler
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.DriveTab
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.GuardLease
import org.lemma.browser.agent.PauseReason
import org.lemma.browser.agent.PreparedBrowserStep
import org.lemma.browser.agent.RequestField
import org.lemma.browser.agent.ScrollDirection
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepRunner
import org.lemma.browser.agent.StepPermission
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.agent.TargetRect
import org.lemma.browser.agent.approval.ApprovalAuthority
import org.lemma.browser.agent.approval.ApprovalDetails
import org.lemma.browser.agent.approval.ApprovalRequestCommitment
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import java.net.URI
import java.time.Instant
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Runs the Kit's real StepRunner and DriveRulePolicy against a controlled browser and UI queue. */
object CommandRuleFenceTest {
    @JvmStatic fun main(args: Array<String>) {
        val live = AtomicBoolean(true)
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val id = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val phone = UUID.randomUUID()
        val session = UUID.randomUUID()
        val client = UUID.randomUUID()
        val grant = UUID.randomUUID()
        val expires = now.plusSeconds(20)
        val command = Queued(id, owner, phone, UUID.randomUUID(), session, grant, 7, 1, 1, Kind.ACT, now, expires, "nonce")
        val claim = Claimed(id, phone, session, 1, Kind.ACT, now, expires, "nonce", JSONObject())
        val work = Work(command, claim, Permit(Mode.DRIVE, session, client, grant, 7, expires)) { live.get() }
        val fence = CommandRuleFence()
        check(fence.idle)
        val defaults = RuleDefaults.bundled()
        val engine = RuleEngine(defaults, passkeyEnabled = true)
        val rules = fence.policy(engine, { origin, action ->
            DriveRuleInputs(RuleRequest(owner.toString(), phone.toString(), session.toString(), defaults.revision,
                origin, action, Preset.STANDARD), approvedInSetup = true)
        }, classifyTarget = ::classifyBrowserTarget)
        val policy = DriveRulePolicy(rules.engine, rules.rules, rules.expectedScriptWrite, rules.classifyTarget)
        trustedMetadataOnlyForBoundClick(work, engine, defaults.revision)
        betaRefusesUnplannedApprovals(work, engine, defaults.revision)
        siteAccessOnlyForBoundCommand(work, engine, defaults.revision)

        // Session setup and attach can succeed for an ordinary selected HTTPS page. That is not
        // authority to bypass the pinned defaults: actual AI reads and steps remain denied.
        val selectedPage = checkNotNull(SessionPage.selected("https://example.com/owner-selected"))
        val selectedOrigin = checkNotNull(SessionPage.origin(selectedPage))
        check(selectedOrigin.value == "https://example.com")
        for (address in listOf(null, "about:blank", "http://example.com/", "https://", "https://owner@example.com/")) {
            check(SessionPage.selected(address) == null)
        }
        val fixtureOrigin = checkNotNull(SessionPage.origin(URI("https://general.fixture.invalid/")))
        fun read(origin: org.lemma.browser.rules.Origin) = RuleRequest(owner.toString(), phone.toString(),
            session.toString(), defaults.revision, origin, ActionClass.READ, Preset.STANDARD)
        check(engine.evaluate(read(selectedOrigin)) == Decision.BLOCKED)
        check(engine.evaluate(read(fixtureOrigin)) == Decision.SESSION_ONLY)
        fence.run(work) {
            check(fence.active && !fence.idle)
            check(policy.evaluate(StepContext(DriveStep.Scroll(ScrollDirection.DOWN), "t1", selectedPage)) == StepPermission.Block)
            check(policy.evaluate(StepContext(DriveStep.Scroll(ScrollDirection.DOWN), "t1",
                URI("https://general.fixture.invalid/"))) == StepPermission.Allow)
            val page = URI("https://general.fixture.invalid/")
            val link = StepTarget(ElementRef("12345:1", "e1"), "link", "Next page", "a", false,
                page.resolve("next"), null, emptyList(), true, TargetRect(0f, 0f, 20f, 20f), requestMethod = "GET")
            for (target in listOf(link, link.copy(requestMethod = null), link.copy(destination = page.resolve("confirm")))) {
                check(classifyBrowserTarget(target) == null) { "Page markup granted authority to follow a link" }
                check(policy.evaluate(StepContext(DriveStep.Click(target.ref), "t1", page, target.destination, target))
                        == StepPermission.Block) { "An unclassified link passed the Kit's click policy" }
            }
            val sensitive = link.copy(role = "textbox", type = "password", sensitive = true, destination = null)
            check(classifyBrowserTarget(sensitive) == ActionClass.SENSITIVE_INPUT)
            check(policy.evaluate(StepContext(DriveStep.Click(sensitive.ref), "t1", page, target = sensitive))
                    is StepPermission.YourTurn) { "A sensitive editor lost its owner handover" }
            CompletableFuture.completedFuture(Unit)
        }.join()
        check(fence.idle && !fence.active)

        val first = DriveStep.Scroll(ScrollDirection.DOWN)
        val second = DriveStep.Scroll(ScrollDirection.UP)
        val effects = mutableListOf<DriveStep>()
        val audited = mutableListOf<StepOutcome>()
        val browser = object : DriveBrowser {
            override fun isAvailable() = true
            override fun tabs(): List<DriveTab> = emptyList()
            override fun prepare(step: DriveStep) = CompletableFuture.completedFuture<PreparedBrowserStep?>(
                object : PreparedBrowserStep {
                    override val context = StepContext(step, "t1", URI("https://general.fixture.invalid/"))
                },
            )
            override fun perform(step: PreparedBrowserStep, stillAuthorized: () -> Boolean): CompletableFuture<Boolean> {
                check(stillAuthorized())
                effects.add(step.context.step)
                return CompletableFuture.completedFuture(true)
            }
            override fun cancelInput() = Unit
        }
        val secondGuard = CompletableFuture<GuardLease?>()
        var armed = 0
        var canceled = 0
        val lease = object : GuardLease {
            override fun finish() = CompletableFuture.completedFuture(true)
            override fun cancel() { canceled++ }
        }
        val guard = DriveGuard {
            armed++
            if (it.step === second) secondGuard else CompletableFuture.completedFuture(lease)
        }
        val ui = ArrayDeque<() -> Unit>()
        val scheduler = object : DriveScheduler {
            override fun nowMillis() = 0L
            override fun after(delayMillis: Long, action: () -> Unit): AutoCloseable {
                if (delayMillis == 0L) dispatch(action)
                return AutoCloseable {}
            }
            override fun dispatch(action: () -> Unit) { ui.addLast(action) }
        }
        fun drainUi() {
            while (ui.isNotEmpty()) ui.removeFirst().invoke()
        }

        val runner = StepRunner(browser, policy, guard, DriveAudit { audited.add(it.outcome) }, scheduler)
        check(runner.giveBack())
        val result = fence.run(work) { runner.run(listOf(first, second)) }
        drainUi()
        check(armed == 2 && effects == listOf(first) && !result.isDone)

        secondGuard.complete(lease)
        Thread { live.set(false) }.apply { start(); join() }
        scheduler.dispatch { runner.pause(PauseReason.LEFT) }
        drainUi()

        check(effects == listOf(first) && canceled == 1) { "An armed step executed after its gateway lease was revoked" }
        check(audited == listOf(StepOutcome.APPLIED, StepOutcome.PAUSED))
        check(result.join().map { it.outcome } == audited) { "Revocation lost the applied first step's receipt" }
        SecureFillCommandTest.runAll(work, defaults)
        RetainedSessionSeatTest.runAll()
        println("A8_COMMAND_RULE_FENCE_PASS")
    }

    private fun betaRefusesUnplannedApprovals(work: Work, engine: RuleEngine, revision: String) {
        val fence = CommandRuleFence()
        val guarded = fence.policy(engine, { origin, action ->
            DriveRuleInputs(RuleRequest(work.command().owner().toString(), work.command().device().toString(),
                work.permit().session().toString(), revision, origin, action, Preset.STANDARD))
        }, classifyTarget = ::classifyBrowserTarget)
        val base = DriveRulePolicy(guarded.engine, guarded.rules, guarded.expectedScriptWrite,
            { context -> guarded.approvalFrom<DriveApprovalMetadata>(context) { null } },
            passkeyEnabled = true, classifyTarget = guarded.classifyTarget)
        val notices = mutableListOf<String>()
        val policy = guarded.explainUnverifiedClicks(base) { notice -> notices.add(notice) }
        val scheduler = object : DriveScheduler {
            override fun nowMillis() = 0L
            override fun after(delayMillis: Long, action: () -> Unit): AutoCloseable = AutoCloseable {}
            override fun dispatch(action: () -> Unit) = action()
        }
        val page = URI("https://general.fixture.invalid/")
        for ((title, path) in listOf("Send message" to "mail/send", "Create account" to "signup", "Delete account" to "delete")) {
            val ref = ElementRef("12345:1", "e1")
            val click = DriveStep.Click(ref)
            val target = StepTarget(ref, "button", title, "submit", false, page.resolve(path), "post", emptyList(),
                true, TargetRect(0f, 0f, 20f, 20f), displaySourceOrigin = "https://general.fixture.invalid")
            val preparedContext = StepContext(click, "t1", page, target.destination, target)
            val browser = object : DriveBrowser {
                override fun isAvailable() = true
                override fun tabs(): List<DriveTab> = emptyList()
                override fun prepare(step: DriveStep) = CompletableFuture.completedFuture<PreparedBrowserStep?>(
                    object : PreparedBrowserStep { override val context = preparedContext },
                )
                override fun perform(step: PreparedBrowserStep, stillAuthorized: () -> Boolean): CompletableFuture<Boolean> =
                    error("An unplanned approval reached browser input")
                override fun cancelInput() = Unit
            }
            val audit = mutableListOf<StepOutcome>()
            val authority = ApprovalAuthority({ error("An unplanned approval reached A18") }, { null })
            val runner = StepRunner(browser, policy, DriveGuard { error("An unplanned approval reached the guard") },
                DriveAudit { audit.add(it.outcome) }, scheduler,
                onState = { check(it.approval == null && it.passkeyApproval == null) }, approvalAuthority = authority)
            check(runner.giveBack())
            notices.clear()
            check(policy.evaluate(preparedContext) == StepPermission.Block && notices.isEmpty())
            val result = fence.run(work, listOf(click)) { runner.run(listOf(click)) }.join()
            check(result.single().outcome == StepOutcome.BLOCKED && audit == listOf(StepOutcome.BLOCKED)) { title }
            check(notices.single() == "Drive blocked this click because the beta could not verify the request details.") { title }
        }
        println("A19_BETA_UNPLANNED_APPROVALS_REFUSED")
    }

    private fun siteAccessOnlyForBoundCommand(work: Work, engine: RuleEngine, revision: String) {
        val fence = CommandRuleFence()
        val live = AtomicBoolean(true)
        val bound = Work(work.command(), work.claim(), work.permit()) { live.get() }
        val origin = checkNotNull(SessionPage.origin(URI("https://general.fixture.invalid/")))
        val request = RuleRequest(work.command().owner().toString(), work.command().device().toString(),
            work.permit().session().toString(), revision, origin, ActionClass.NAVIGATE, Preset.STANDARD)
        val inputs = { _: org.lemma.browser.rules.Origin, _: ActionClass -> DriveRuleInputs(request) }
        var asks = 0
        InstalledRuleEvaluation.bind(engine, { _, evaluated, _, _, _, forStep ->
            check(evaluated == request && forStep)
            asks++
            Decision.BLOCKED
        }, { false }, { true })
        InstalledRuleEvaluation.bindOriginInputs(engine, inputs)
        try {
            fence.requestSiteAccess(engine, origin, inputs)
            fence.run(bound) {
                fence.requestSiteAccess(engine, origin, inputs)
                fence.requestSiteAccess(engine, origin) { _, _ -> DriveRuleInputs(request.copy(phoneId = "wrong-phone")) }
                fence.requestSiteAccess(engine, origin) { _, _ ->
                    live.set(false)
                    DriveRuleInputs(request)
                }
                CompletableFuture.completedFuture(Unit)
            }.join()
            fence.requestSiteAccess(engine, origin, inputs)
            check(asks == 1) { "Only the current command can ask for access to its exact destination" }
        } finally {
            InstalledRuleEvaluation.unbind(engine)
        }
    }

    private fun trustedMetadataOnlyForBoundClick(work: Work, engine: RuleEngine, revision: String) {
        val fence = CommandRuleFence()
        val live = AtomicBoolean(true)
        val localWork = Work(work.command(), work.claim(), work.permit()) { live.get() }
        val page = URI("https://general.fixture.invalid/message")
        val origin = checkNotNull(SessionPage.origin(page))
        val click = DriveStep.Click(ElementRef("12345:1", "e1"))
        val target = StepTarget(click.target, "button", "Send message", "submit", false, page, "post", emptyList(),
            true, TargetRect(0f, 0f, 20f, 20f), displaySourceOrigin = origin.value)
        val context = StepContext(click, "t1", page, page, target)
        val inputs = { site: org.lemma.browser.rules.Origin, action: ActionClass ->
            DriveRuleInputs(RuleRequest(work.command().owner().toString(), work.command().device().toString(),
                work.permit().session().toString(), revision, site, action, Preset.STANDARD))
        }
        val guarded = fence.policy(engine, inputs, classifyTarget = { ActionClass.SEND })
        val noTrustedClass = fence.policy(engine, inputs, classifyTarget = ::classifyBrowserTarget)
        val details = ApprovalDetails.Send(listOf("owner@example.invalid"), emptyList(), emptyList(),
            "Fixture subject", "Fixture body")
        val plan = DriveApprovalMetadata(details, ApprovalRequest("POST", page, listOf(RequestField("subject", details.subject))))
        var reads = 0
        val lookup = { exact: CommandRuleFence.ApprovalTarget ->
            reads++
            check(exact.command == work.command().id() && exact.rule.origin == origin && exact.rule.action == ActionClass.SEND)
            check(exact.rule.sessionId == work.permit().session().toString() && exact.rule.policyRevision == revision)
            check(exact.tabId == "t1" && exact.element == click.target)
            plan
        }
        check(guarded.approvalFrom(context, lookup) == null)
        fence.run(localWork, listOf(click)) {
            check(guarded.approvalFrom(context, lookup) === plan)
            var absentPlanLookups = 0
            check(guarded.approvalFrom<Any>(context) { absentPlanLookups++; null } == null)
            check(absentPlanLookups == 1)
            check(noTrustedClass.approvalFrom(context, lookup) == null)
            check(guarded.approvalFrom(context.copy(step = click.copy()), lookup) == null)
            check(guarded.approvalFrom(context.copy(target = target.copy(ref = ElementRef("12345:2", "e1"))), lookup) == null)
            check(guarded.approvalFrom(context.copy(displaySourceOrigin = "https://elsewhere.invalid"), lookup) == null)
            check(guarded.approvalFrom(context.copy(target = target.copy(sensitive = true)), lookup) == null)
            check(guarded.approvalFrom(context.copy(target = target.copy(previewComplete = false)), lookup) == null)
            check(reads == 1)
            val kitPolicy = DriveRulePolicy(guarded.engine, guarded.rules, guarded.expectedScriptWrite,
                { guarded.approvalFrom(it, lookup) }, passkeyEnabled = true, classifyTarget = guarded.classifyTarget)
            val boundContext = context.copy(approvalStepId = "fixture-step",
                approvalRequestBinder = ApprovalRequestCommitment.Binder())
            val approval = kitPolicy.evaluate(boundContext) as StepPermission.Passkey
            check(approval.summary.details === details && approval.summary.requestCommitment != null)
            check(approval.summary.sessionId == work.permit().session().toString() && approval.summary.element == click.target)
            check(approval.requirement.stepSummaryDigest == approval.summary.digest)
            check(guarded.approvalFrom(context) { live.set(false); plan } == null)
            CompletableFuture.completedFuture(Unit)
        }.join()
        check(guarded.approvalFrom(context, lookup) == null)
    }
}
