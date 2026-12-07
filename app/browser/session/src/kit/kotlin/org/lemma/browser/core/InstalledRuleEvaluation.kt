package org.lemma.browser.core

import org.lemma.browser.rules.Decision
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

    private data class Host(val evaluation: Evaluation, val siteAccessAuthenticating: () -> Boolean)
    private val hosts = WeakHashMap<RuleEngine, Host>()

    fun bind(engine: RuleEngine, evaluation: Evaluation, siteAccessAuthenticating: () -> Boolean) {
        synchronized(hosts) { hosts[engine] = Host(evaluation, siteAccessAuthenticating) }
    }

    fun unbind(engine: RuleEngine) {
        synchronized(hosts) { hosts.remove(engine) }
    }

    fun siteAccessAuthenticating(engine: RuleEngine): Boolean = host(engine)?.siteAccessAuthenticating?.invoke() == true

    fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, session: ScopedRule?,
                 relaxation: SignedRelaxation?, forStep: Boolean = false): Decision {
        val evaluation = host(engine)?.evaluation ?: return engine.evaluate(request, site, session, relaxation)
        return evaluation.evaluate(engine, request, site, session, relaxation, forStep)
    }

    private fun host(engine: RuleEngine) = synchronized(hosts) { hosts[engine] }
}
