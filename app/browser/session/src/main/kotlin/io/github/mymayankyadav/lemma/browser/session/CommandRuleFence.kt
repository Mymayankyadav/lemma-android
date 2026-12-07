package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.agent.RequestEndpoint
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.core.InstalledRuleEvaluation
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/** Makes the Kit's per-dispatch rule checks observe the gateway's current command lease. */
internal class CommandRuleFence {
    private val bound = AtomicReference<Work?>()
    val idle: Boolean get() = bound.get() == null
    val active: Boolean get() = bound.get()?.let(::current) == true

    fun <T> run(work: Work, execute: () -> CompletableFuture<T>): CompletableFuture<T> {
        check(work.active().asBoolean && bound.compareAndSet(null, work)) { "The command cannot be bound to the Kit" }
        try {
            val reply = execute()
            reply.whenComplete { _, _ -> bound.compareAndSet(work, null) }
            return reply
        } catch (failure: Throwable) {
            bound.compareAndSet(work, null)
            throw failure
        }
    }

    fun policy(
        engine: RuleEngine,
        inputs: (Origin, ActionClass) -> DriveRuleInputs?,
        expectedScriptWrite: (StepContext) -> RequestEndpoint? = { null },
        classifyTarget: (StepTarget) -> ActionClass?,
    ): DriveRulePolicy = DriveRulePolicy(engine, { origin, action ->
        bound.get()?.takeIf(::current)?.let { work ->
            inputs(origin, action)?.takeIf { rule ->
                val request = rule.request
                request.ownerId == work.command().owner().toString() &&
                    request.phoneId == work.command().device().toString() &&
                    request.sessionId == work.permit().session().toString() && current(work)
            }
        }
    }, expectedScriptWrite, classifyTarget)

    private fun current(work: Work): Boolean = bound.get() === work && work.active().asBoolean

    /** Preparation may discover a destination before DriveRulePolicy runs. Only a live command may ask. */
    fun requestSiteAccess(engine: RuleEngine, origin: Origin, inputs: (Origin, ActionClass) -> DriveRuleInputs?) {
        if (!InstalledRuleEvaluation.siteAccessEnabled(engine)) return
        val work = bound.get()?.takeIf(::current) ?: return
        val rule = inputs(origin, ActionClass.NAVIGATE) ?: return
        val request = rule.request
        if (request.origin != origin || request.action != ActionClass.NAVIGATE ||
            request.ownerId != work.command().owner().toString() || request.phoneId != work.command().device().toString() ||
            request.sessionId != work.permit().session().toString() || !current(work)) return
        InstalledRuleEvaluation.evaluate(engine, request, rule.site, rule.session, rule.relaxation, forStep = true)
    }
}
