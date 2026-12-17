package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveAuditEvent
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.StepKind
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.shell.history.HistoryStore
import java.util.concurrent.CompletableFuture

/** Uses the guarded seat's rule inputs and audit for reads from personal history. */
class GeckoKitHistory(
    history: HistoryStore,
    engine: RuleEngine,
    inputs: (Origin, ActionClass) -> DriveRuleInputs?,
    audit: DriveAudit,
) : GeckoKitCommands.History {
    private val reader = GuardedHistory({ count ->
        val reply = CompletableFuture<List<GuardedHistory.Entry>>()
        history.recent(0, count) { result ->
            result.onSuccess { entries ->
                reply.complete(entries.map { GuardedHistory.Entry(it.id, it.address, it.title) })
            }.onFailure { reply.completeExceptionally(it) }
        }
        reply
    }, { work, value ->
        val origin = Origin.parse(value)
        val rules = origin?.let { inputs(it, ActionClass.READ) }
        val request = rules?.request
        if (rules == null || request == null || request.origin != origin || request.action != ActionClass.READ ||
            request.ownerId != work.command().owner().toString() ||
            request.phoneId != work.command().device().toString() ||
            request.sessionId != work.permit().session().toString()
        ) false else when (InstalledRuleEvaluation.evaluate(engine, request, rules.site, rules.session, rules.relaxation)) {
            Decision.ALLOW -> true
            Decision.SESSION_ONLY -> rules.approvedInSetup
            else -> false
        }
    }, { origin, allowed ->
        audit.record(DriveAuditEvent(StepKind.READ_MAP, null, origin,
            if (allowed) StepOutcome.APPLIED else StepOutcome.BLOCKED))
    })

    override fun read(work: Work, count: Int): CompletableFuture<Outcome> = reader.read(work, count)
}
