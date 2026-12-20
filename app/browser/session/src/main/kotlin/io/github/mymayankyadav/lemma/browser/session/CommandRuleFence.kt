package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.BoundDriveStep
import org.lemma.browser.agent.DrivePolicy
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.RequestEndpoint
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepKind
import org.lemma.browser.agent.StepPermission
import org.lemma.browser.agent.StepResult
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.agent.classify.ClassifiedDrivePolicy
import org.lemma.browser.agent.classify.DriveClassifier
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/** Makes the Kit's per-dispatch rule checks observe the gateway's current command lease. */
internal class CommandRuleFence {
    private class Bound(val work: Work, steps: List<DriveStep>) {
        val originals = steps.toList()
        val steps = originals.toMutableList()
    }
    private val bound = AtomicReference<Bound?>()
    val idle: Boolean get() = bound.get() == null
    val active: Boolean get() = bound.get()?.let(::current) == true

    /** Bind once to the observed tab. A later selection must produce stale_tab, never a refreshed binding. */
    fun dispatchBoundSteps(
        work: Work,
        steps: List<DriveStep>,
        binding: DriveTabBinding,
        legacy: (List<BoundDriveStep>) -> CompletableFuture<List<StepResult>>,
        classified: (List<BoundDriveStep>, (DriveStep, DriveStep) -> Boolean) -> CompletableFuture<List<StepResult>>,
    ): CompletableFuture<List<StepResult>> = dispatchSteps(work, steps,
        { batch -> legacy(batch.map { BoundDriveStep(it, binding) }) },
        { batch, renew -> classified(batch.map { BoundDriveStep(it, binding) }, renew) },
    )

    fun dispatchSteps(
        work: Work, steps: List<DriveStep>, legacy: (List<DriveStep>) -> CompletableFuture<List<StepResult>>,
        classified: (List<DriveStep>, (DriveStep, DriveStep) -> Boolean) -> CompletableFuture<List<StepResult>>,
    ): CompletableFuture<List<StepResult>> {
        if (work.command().protocol() != 3) return legacy(steps)
        val call = checkNotNull(bound.get())
        check(call.work === work && current(call) && work.command().kind() == Kind.ACT &&
            work.permit().mode() == Mode.DRIVE && steps.size == call.steps.size &&
            steps.indices.all { steps[it] === call.originals[it] && steps[it] === call.steps[it] })
        return classified(steps) renew@{ original, renewed ->
            // Only the Kit's native ReviewReferences proof issues this callback. An ordinary copy,
            // a different document, a changed action or a stale command must never inherit authority.
            if (!current(call) || !sameAction(original, renewed)) return@renew false
            // A dispatchable replacement cannot itself authorize another renewal.
            val index = call.originals.indices.singleOrNull { call.originals[it] === original } ?: return@renew false
            if (call.steps[index] !== original || call.originals.any { it === renewed } ||
                call.steps.any { it === renewed }) return@renew false
            call.steps[index] = renewed
            current(call)
        }
    }

    private fun sameAction(original: DriveStep, renewed: DriveStep): Boolean {
        fun sameRef(before: ElementRef, after: ElementRef) = before.ref == after.ref &&
            before.snapshotId.substringBefore(':') == after.snapshotId.substringBefore(':')
        return when (original) {
            is DriveStep.Click -> renewed is DriveStep.Click && sameRef(original.target, renewed.target)
            is DriveStep.Type -> renewed is DriveStep.Type && original.text == renewed.text &&
                sameRef(original.target, renewed.target)
            is DriveStep.Select -> renewed is DriveStep.Select && sameRef(original.target, renewed.target) &&
                sameRef(original.option, renewed.option) && original.target.snapshotId == original.option.snapshotId &&
                renewed.target.snapshotId == renewed.option.snapshotId
            is DriveStep.Check -> renewed is DriveStep.Check && original.checked == renewed.checked &&
                sameRef(original.target, renewed.target)
            is DriveStep.Download -> renewed is DriveStep.Download && sameRef(original.target, renewed.target)
            else -> false
        }
    }

    /** Only the exact live v3 ACT family moves to B48's classifier. Snapshot, payment, secure-fill
     * and earlier command paths retain their installed policy and proof handling. */
    fun dispatchPolicy(legacy: DrivePolicy, inputs: PolicyInputs): DrivePolicy {
        val classified = ClassifiedDrivePolicy(DriveClassifier(), inputs.engine, inputs.rules, inputs.expectedScriptWrite)
        return DrivePolicy { context ->
            val call = bound.get()
            // ReadMap is internal to browser-core. Its public action distinguishes it from MediaInfo,
            // which also has the READ_MAP kind. Neither can substitute for an ACT step.
            val mapRead = context.step.kind == StepKind.READ_MAP && context.step.action == "read_map"
            if (call == null || call.work.command().protocol() != 3 || mapRead) {
                legacy.evaluate(context)
            } else if (call.work.command().kind() != Kind.ACT || call.work.permit().mode() != Mode.DRIVE ||
                !current(call) || context.step is DriveStep.SecureFill || call.steps.none { it === context.step }) {
                StepPermission.Block
            } else {
                val decision = classified.evaluate(context)
                if (current(call)) decision else StepPermission.Block
            }
        }
    }

    /** Identifiers needed to look up an owner-trusted plan. No page text or form fields cross this boundary. */
    internal data class ApprovalTarget(val command: UUID, val rule: RuleRequest, val element: ElementRef, val tabId: String)

    internal class PolicyInputs(
        val engine: RuleEngine,
        val rules: (Origin, ActionClass) -> DriveRuleInputs?,
        val expectedScriptWrite: (StepContext) -> RequestEndpoint?,
        val classifyTarget: (StepTarget) -> ActionClass?,
        private val approvalTarget: (StepContext) -> ApprovalTarget?,
        private val unverifiedClick: (StepContext) -> Boolean,
    ) {
        fun <T> approvalFrom(context: StepContext, lookup: (ApprovalTarget) -> T?): T? {
            val target = approvalTarget(context) ?: return null
            val plan = lookup(target) ?: return null
            return plan.takeIf { approvalTarget(context) == target }
        }

        fun explainUnverifiedClicks(policy: DrivePolicy, show: (String) -> Unit): DrivePolicy = DrivePolicy { context ->
            val decision = policy.evaluate(context)
            if (decision == StepPermission.Block && unverifiedClick(context)) {
                show("Drive blocked this click because the beta could not verify the request details.")
            }
            decision
        }
    }

    fun <T> run(work: Work, steps: List<DriveStep> = emptyList(), execute: () -> CompletableFuture<T>): CompletableFuture<T> {
        val call = Bound(work, steps)
        check(work.active().asBoolean && bound.compareAndSet(null, call)) { "The command cannot be bound to the Kit" }
        try {
            val reply = execute()
            // Release before a dependent stage can start a guarded follow-up read.
            // CompletableFuture invokes sibling callbacks in no guaranteed order.
            val released = reply.whenComplete { _, _ -> bound.compareAndSet(call, null) }
            released.whenComplete { _, _ -> if (released.isCancelled) {
                reply.cancel(false)
                bound.compareAndSet(call, null)
            } }
            return released
        } catch (failure: Throwable) {
            bound.compareAndSet(call, null)
            throw failure
        }
    }

    fun policy(
        engine: RuleEngine,
        inputs: (Origin, ActionClass) -> DriveRuleInputs?,
        expectedScriptWrite: (StepContext) -> RequestEndpoint? = { null },
        classifyTarget: (StepTarget) -> ActionClass?,
    ): PolicyInputs {
        val rules = { origin: Origin, action: ActionClass ->
            bound.get()?.let { boundInputs(it, origin, action, inputs) }
        }
        val approvalTarget = approval@{ context: StepContext ->
            val call = bound.get()?.takeIf(::current) ?: return@approval null
            val work = call.work
            if (work.command().kind() != Kind.ACT || work.permit().mode() != Mode.DRIVE) return@approval null
            val click = context.step as? DriveStep.Click ?: return@approval null
            val target = context.target ?: return@approval null
            if (call.steps.none { it === click } || click.target != target.ref || target.sensitive || !target.previewComplete) {
                return@approval null
            }
            val origin = SessionPage.origin(context.page) ?: return@approval null
            if (context.displaySourceOrigin != origin.value || context.tabId.isBlank()) return@approval null
            val action = classifyTarget(target)?.takeIf { it.requiresPasskey &&
                it != ActionClass.SECRET_FILL_CODE && it != ActionClass.SECRET_FILL_PASSWORD } ?: return@approval null
            val rule = boundInputs(call, origin, action, inputs)?.request ?: return@approval null
            ApprovalTarget(work.command().id(), rule, click.target, context.tabId)
        }
        val unverifiedClick = click@{ context: StepContext ->
            val call = bound.get()?.takeIf(::current) ?: return@click false
            val step = context.step as? DriveStep.Click ?: return@click false
            val target = context.target ?: return@click false
            call.work.command().kind() == Kind.ACT && call.work.permit().mode() == Mode.DRIVE &&
                call.steps.any { it === step } && step.target == target.ref && !target.sensitive &&
                classifyTarget(target) == null && current(call)
        }
        return PolicyInputs(engine, rules, expectedScriptWrite, classifyTarget, approvalTarget, unverifiedClick)
    }

    private fun boundInputs(
        call: Bound,
        origin: Origin,
        action: ActionClass,
        inputs: (Origin, ActionClass) -> DriveRuleInputs?,
    ): DriveRuleInputs? {
        if (!current(call)) return null
        val work = call.work
        return inputs(origin, action)?.takeIf { rule ->
            val request = rule.request
            request.ownerId == work.command().owner().toString() &&
                request.phoneId == work.command().device().toString() &&
                request.sessionId == work.permit().session().toString() && request.origin == origin &&
                request.action == action && current(call)
        }
    }

    private fun current(call: Bound): Boolean = bound.get() === call && call.work.active().asBoolean

    /** Preparation may discover a destination before DriveRulePolicy runs. Only a live command may ask. */
    fun requestSiteAccess(engine: RuleEngine, origin: Origin, inputs: (Origin, ActionClass) -> DriveRuleInputs?) {
        if (!InstalledRuleEvaluation.siteAccessEnabled(engine)) return
        val call = bound.get() ?: return
        val rule = boundInputs(call, origin, ActionClass.NAVIGATE, inputs) ?: return
        InstalledRuleEvaluation.evaluate(engine, rule.request, rule.site, rule.session, rule.relaxation, forStep = true)
    }
}
