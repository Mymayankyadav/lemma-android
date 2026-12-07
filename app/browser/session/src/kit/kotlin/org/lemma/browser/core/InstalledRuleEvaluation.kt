package org.lemma.browser.core

import org.lemma.browser.rules.Decision
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.ScopedRule
import org.lemma.browser.rules.SignedRelaxation
import java.util.WeakHashMap

/** Adds authenticated host inputs at the Kit's decision boundary without changing its rule engine. */
object InstalledRuleEvaluation {
    fun interface Evaluation {
        fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, session: ScopedRule?,
                     relaxation: SignedRelaxation?, forStep: Boolean): Decision
    }

    private data class Host(val evaluation: Evaluation, val siteAccessAuthenticating: () -> Boolean,
                            val ownerWatching: () -> Boolean,
                            val inputs: ((Origin, ActionClass) -> DriveRuleInputs?)? = null)
    private val hosts = WeakHashMap<RuleEngine, Host>()

    fun bind(engine: RuleEngine, evaluation: Evaluation, siteAccessAuthenticating: () -> Boolean,
             ownerWatching: () -> Boolean) {
        synchronized(hosts) { hosts[engine] = Host(evaluation, siteAccessAuthenticating, ownerWatching) }
    }

    fun unbind(engine: RuleEngine) {
        synchronized(hosts) { hosts.remove(engine) }
    }

    fun bindOriginInputs(engine: RuleEngine, inputs: (Origin, ActionClass) -> DriveRuleInputs?) {
        synchronized(hosts) { hosts[engine]?.let { hosts[engine] = it.copy(inputs = inputs) } }
    }

    fun siteAccessEnabled(engine: RuleEngine): Boolean = host(engine)?.inputs != null

    /** Every foreign origin gets its own current site/session rules, never the selected page's rules. */
    fun evaluateOrigin(engine: RuleEngine, origin: Origin, action: ActionClass, expected: RuleRequest? = null): Decision? {
        val host = host(engine) ?: return null
        val rules = host.inputs?.invoke(origin, action) ?: return Decision.BLOCKED
        if (rules.request.origin != origin || rules.request.action != action ||
            (expected != null && rules.request.copy(origin = expected.origin, action = expected.action) != expected))
            return Decision.BLOCKED
        return host.evaluation.evaluate(engine, rules.request, rules.site, rules.session, rules.relaxation, false)
    }

    fun allowsSetupRead(engine: RuleEngine, origin: Origin, expected: RuleRequest): Boolean {
        val inputs = host(engine)?.inputs?.invoke(origin, ActionClass.READ) ?: return false
        return when (evaluateOrigin(engine, origin, ActionClass.READ, expected)) {
            Decision.ALLOW -> true
            Decision.SESSION_ONLY -> inputs.approvedInSetup
            else -> false
        }
    }

    fun siteAccessAuthenticating(engine: RuleEngine): Boolean = host(engine)?.siteAccessAuthenticating?.invoke() == true

    fun ownerWatching(engine: RuleEngine): Boolean = host(engine)?.let {
        runCatching { it.ownerWatching() }.getOrDefault(false)
    } ?: true

    fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, session: ScopedRule?,
                 relaxation: SignedRelaxation?, forStep: Boolean = false): Decision {
        val evaluation = host(engine)?.evaluation ?: return engine.evaluate(request, site, session, relaxation)
        return evaluation.evaluate(engine, request, site, session, relaxation, forStep)
    }

    private fun host(engine: RuleEngine) = synchronized(hosts) { hosts[engine] }
}
