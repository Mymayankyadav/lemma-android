package io.github.mymayankyadav.lemma.browser.journey

/**
 * The adapter set is chosen at build time. The legacy Kit adapter keeps the landed Drive workflow
 * behaviour: discovery, binding, the runner, Stop and the existing wake path. The journey gates apply
 * only when the journey adapter set is compiled in, even if its runtime check later fails.
 */
internal object WorkflowGates {
    /** Run discovery needs journey admission only with the journey adapter set. */
    fun discovery(legacyKit: Boolean, admitted: Boolean) = legacyKit || admitted

    /** A later admission change fences discovery callbacks only with the journey adapter set. */
    fun admissionCurrent(legacyKit: Boolean, unchanged: Boolean) = legacyKit || unchanged

    /** Signed schedules, the alert opt-in and the schedule row exist only with the journey adapter set. */
    fun schedules(legacyKit: Boolean) = !legacyKit

    /** The legacy adapter has no native controls to mount, so a run binds as it did before them. */
    fun withoutControls(legacyKit: Boolean): AutoCloseable? = if (legacyKit) AutoCloseable {} else null

    /** One shared Companion host links the journey controls; the legacy adapter keeps the one A48 landed. */
    fun sharedCompanion(legacyKit: Boolean) = !legacyKit
}
