package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.util.UUID

/** Identifies an existing run. All authority comes from the enrolled Drive session. */
internal data class SearchRun(val task: String, val run: String) {
    init {
        require(task.matches(Regex("[A-Za-z0-9_-]{8,96}")))
        require(run.length == 36 && UUID.fromString(run).toString() == run)
    }

    val returnPath: String get() = "/life?section=workflows&task=$task&run=$run"
}

internal enum class RunBlock(val message: String) {
    OWNER("This run belongs to another profile"),
    STALE("This link is out of date"),
    TAB("The tab changed — review again"),
    PHONE("Waiting for your phone"),
    LOCK("Paused when the screen locked. Resume?"),
    CHECK("Checking what happened…"),
}

/** Captured from a foreground, authenticated phone. A link cannot supply a seat or a decision. */
internal class SearchRunCheck(val link: SearchRun, val seat: WorkflowSeat, private val issued: Long) {
    fun refusal(owner: String?, current: WorkflowSeat?, foreground: Boolean, now: Long): RunBlock? = when {
        owner != seat.owner -> RunBlock.OWNER
        !foreground -> RunBlock.LOCK
        now < issued || now - issued >= 60_000L -> RunBlock.STALE
        current == null -> RunBlock.PHONE
        seat.task != link.task || current.task != link.task || current.device != seat.device ||
            current.generation != seat.generation || current.session != seat.session -> RunBlock.STALE
        current.owner != owner -> RunBlock.OWNER
        current != seat -> RunBlock.TAB
        else -> null
    }

    fun match(rows: List<WorkflowChoice>): WorkflowChoice? = rows.singleOrNull { it.run == link.run }

    /** Re-resolve after the explicit tap. Object identity in WorkflowDiscovery spends only this fresh offer. */
    fun fresh(previous: WorkflowChoice, rows: List<WorkflowChoice>): WorkflowChoice? =
        match(rows)?.takeIf { it == previous }
}
