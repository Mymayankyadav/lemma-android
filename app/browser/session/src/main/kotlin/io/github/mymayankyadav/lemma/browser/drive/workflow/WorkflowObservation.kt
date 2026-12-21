package io.github.mymayankyadav.lemma.browser.drive.workflow

/** The installed B53 port projects only the native observation identity and elapsed-time bounds. */
internal data class WorkflowObservation(
    val stamp: RunStamp, val task: String, val generation: Long, val tab: String,
    val profile: String, val tabVersion: Long, val step: String, val kind: String, val alias: String,
    val resourceId: String, val sourceRevision: String, val sampledAt: Long, val freshUntil: Long,
) {
    fun current(state: LiveWorkflow, cp: Cursor, program: WorkflowProgram): Boolean {
        val target = state.binding
        val wait = cp.wire.optJSONObject("wait") ?: return false
        return cp.status == "waiting" && cp.stamp == stamp && state.observation == this &&
            target.task == task && target.generation == generation && target.tab == tab &&
            target.profile == profile && target.tabVersion == tabVersion &&
            program.ops[checkNotNull(cp.pc)].text("node_id") == step &&
            program.resources[alias]?.text("kind") == "tab" && wait.value("alias") == alias &&
            wait.value("signal") == kind && kind in setOf("page_ready", "value_change", "media_ready", "selector") &&
            sourceRevision.isNotBlank() && resourceId.isNotBlank() && sampledAt >= 0 &&
            sampledAt <= state.elapsedMillis && state.elapsedMillis < freshUntil
    }
}
