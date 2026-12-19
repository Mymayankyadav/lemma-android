package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.time.Instant
import org.lemma.browser.shell.companion.drive.DecisionBinding
import org.lemma.browser.shell.companion.drive.DecisionEffect
import org.lemma.browser.shell.companion.drive.DecisionRequest
import org.lemma.browser.shell.companion.drive.DecisionState
import org.lemma.browser.shell.companion.drive.DriveLiveTab
import org.lemma.browser.shell.companion.drive.DriveTaskEvent
import org.lemma.browser.shell.companion.drive.DriveTaskSnapshot

internal fun WorkflowBinding.tabIn(view: DriveTaskSnapshot): DriveLiveTab? {
    if (view.task.value != task || view.sessionRef != session || view.generation != generation) return null
    return view.liveTabs.singleOrNull { it.ref == tab }?.takeIf {
        it.profile.wire == profile && it.version.toLong() == tabVersion
    }
}

/** The authenticated stage lookup pins the precise native request. A plan cannot supply a decision. */
internal data class DriveRevision(
    val stageRef: String, val decisionRef: String?, val alias: String, val expectedVersion: Long,
    val ref: String, val revision: Int, val digest: String,
) {
    fun pin(): String = fingerprint(jsonArray(listOf(stageRef, alias, expectedVersion, ref, revision, digest))
        .toString().toByteArray())

    fun resolve(
        view: DriveTaskSnapshot, binding: WorkflowBinding, stage: String, decision: String?,
        destination: String, version: Long, now: Instant,
    ): DecisionRequest? {
        if (binding.tabIn(view) == null || now.toEpochMilli() >= binding.expiresAt ||
            stage != stageRef || decision != decisionRef || alias != destination || version != expectedVersion) return null
        val card = view.events.filterIsInstance<DriveTaskEvent.Decision>().singleOrNull {
            val scope = it.scope
            scope.task == view.task && scope.sessionRef == binding.session && scope.tabRef == binding.tab &&
                scope.profile?.wire == binding.profile && scope.transient == it.request.transient &&
                it.request.ref.value == ref && it.request.revision == revision && it.request.digest == digest
        }?.request ?: return null
        if (card.effect != DecisionEffect.SAVE || card.tabRef != binding.tab ||
            card.fileVersion?.let { it.toLong() != version } == true ||
            !DecisionBinding.matches(card, view, now) || !DecisionBinding.current(card, view)) return null
        if (view.events.filterIsInstance<DriveTaskEvent.Receipt>().any {
                it.ref == card.ref && it.revision == revision
            }) return null
        val required = if (decision == null) DecisionState.WAITING else DecisionState.APPROVED
        return card.takeIf { it.state == required }
    }
}
