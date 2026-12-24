package org.lemma.browser.approvals

import org.lemma.browser.agent.DrivePolicy
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.PersonalReadGate
import org.lemma.browser.rules.Origin

/**
 * The installed seat accepts DrivePolicy because Android composes command and
 * file dispatch. Apply B52's own gate outside both paths, before classification.
 */
internal fun DrivePolicy.withPersonalReadGate(
    currentProfile: (String) -> DriveTabBinding?,
    allowsRead: (DriveTabBinding, Origin) -> Boolean,
    onReadNeeded: (DriveTabBinding, Origin) -> Unit,
): DrivePolicy = PersonalReadGate(currentProfile, allowsRead, onReadNeeded).protect(this)
