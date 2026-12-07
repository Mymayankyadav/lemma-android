package io.github.mymayankyadav.lemma.browser.session

import org.lemma.browser.agent.StepTarget
import org.lemma.browser.rules.ActionClass

/** Page markup cannot prove that a link or GET is read-only. */
internal fun classifyBrowserTarget(target: StepTarget): ActionClass? =
    ActionClass.SENSITIVE_INPUT.takeIf { target.sensitive }
