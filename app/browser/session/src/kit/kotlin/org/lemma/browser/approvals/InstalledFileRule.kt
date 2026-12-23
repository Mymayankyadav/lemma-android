package org.lemma.browser.approvals

import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine

/**
 * The Kit's own answer for an approved file, from the live rules of one session. Without rules of this session, and
 * after a failure, the answer is no.
 */
fun approvedFileRule(
    engine: RuleEngine, session: String, inputs: (Origin, ActionClass) -> DriveRuleInputs?,
): (List<String>) -> Boolean {
    val rules = DriveRulePolicy(engine, inputs = { origin, action ->
        inputs(origin, action)?.takeIf { it.request.sessionId == session }
    }) { null }
    return { origins -> runCatching { rules.allowsApprovedUpload(origins) }.getOrDefault(false) }
}
