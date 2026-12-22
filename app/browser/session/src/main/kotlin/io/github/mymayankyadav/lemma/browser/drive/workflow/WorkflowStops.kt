package io.github.mymayankyadav.lemma.browser.drive.workflow

import org.json.JSONObject

/** Names a run, or a whole task, that the owner stopped. It carries no program, value or authority to continue. */
internal data class PendingStop(val task: String, val device: String = WHOLE_TASK, val run: String = WHOLE_TASK) {
    val wholeTask get() = run == WHOLE_TASK

    init {
        require(task.matches(Regex("[A-Za-z0-9_-]{8,96}")) && device.matches(opaqueId) && run.matches(opaqueId))
    }

    private companion object { const val WHOLE_TASK = "whole-task" }
}

/** What the first attempt left behind. LOST: neither Core nor the phone's storage has the Stop. */
internal enum class StopAttempt { CONFIRMED, WAITING, LOST }

/** The stopped runs and tasks of one owner that Core has not confirmed, in one encrypted slot. A Stop is written
 * here before it is first sent, and is sent again until Core confirms it, also after a restart. */
internal class WorkflowStops(
    private val ledger: WorkflowJournal,
    private val now: () -> Long = System::currentTimeMillis,
    private val checkpoint: (PendingStop) -> WorkflowJournal,
) {
    private data class Item(val stop: PendingStop, val since: Long)

    private var last: Long? = null
    private var failures = 0

    private fun items(row: JSONObject?) = row?.rows("stops").orEmpty().map {
        Item(PendingStop(it.text("task"), it.text("device"), it.text("run")), it.number("since"))
    }

    private fun change(edit: (List<Item>) -> List<Item>) {
        while (true) {
            val row = ledger.read()
            val before = items(row)
            val after = edit(before)
            if (after == before) return
            val next = JSONObject().put("stops", jsonArray(after.takeLast(MAX_ITEMS).map {
                JSONObject().put("task", it.stop.task).put("device", it.stop.device).put("run", it.stop.run)
                    .put("since", it.since)
            }))
            if (ledger.replace(row?.number("serial") ?: 0L, next)) return
        }
    }

    /** A list that cannot be read may name any run, so every run counts as stopped until it can be read. */
    fun waiting(run: String) = runCatching { items(ledger.read()).any { it.stop.run == run } }.getOrDefault(true)

    fun add(stop: PendingStop) = change { all -> if (all.any { it.stop == stop }) all else all + Item(stop, now()) }

    /** The attempt at the owner's tap. A phone that cannot store the Stop still sends it. */
    fun begin(stop: PendingStop, post: (PendingStop) -> Boolean): StopAttempt {
        val kept = runCatching { add(stop) }.isSuccess
        if (!runCatching { post(stop) }.getOrDefault(false)) return if (kept) StopAttempt.WAITING else StopAttempt.LOST
        runCatching { confirm(stop) }
        return StopAttempt.CONFIRMED
    }

    fun confirm(stop: PendingStop) {
        val journal = if (stop.wholeTask) null else checkpoint(stop)
        while (journal != null) {
            val row = journal.read()?.takeIf { it.optBoolean("stop_pending") } ?: break
            row.remove("stop_pending")
            if (journal.replace(row.number("serial"), row)) break
        }
        change { all -> all.filterNot { it.stop == stop } }
    }

    /** Sends what waits and returns the delay until the next attempt, or null when nothing is left.
     * A call soon after an attempt only waits for the gap to end. One refused run moves behind the others. */
    fun send(elapsed: Long, post: (PendingStop) -> Boolean): Long? {
        change { all -> all.filter { now() - it.since < if (it.stop.wholeTask) KEEP_TASK_MS else KEEP_MS } }
        val waiting = items(ledger.read()).map { it.stop }
        if (waiting.isEmpty()) {
            last = null
            failures = 0
            return null
        }
        val since = last?.let { elapsed - it }
        if (since != null && since in 0 until MIN_GAP_MS) return MIN_GAP_MS - since
        last = elapsed
        for (stop in waiting) {
            // A checkpoint that cannot be read keeps only its own Stop waiting.
            if (runCatching { post(stop).also { if (it) confirm(stop) } }.getOrDefault(false)) {
                failures = 0
                continue
            }
            failures++
            change { all -> all.filterNot { it.stop == stop } + all.filter { it.stop == stop } }
            return delay()
        }
        last = null
        return null
    }

    private fun delay() = minOf(FIRST_DELAY_MS shl (failures - 1).coerceIn(0, 6), MAX_DELAY_MS)

    private companion object {
        const val MIN_GAP_MS = 30_000L
        const val FIRST_DELAY_MS = 60_000L
        const val MAX_DELAY_MS = 3_600_000L
        const val KEEP_MS = 31 * 86_400_000L
        // Core ends a phone's task, its participants and its grants within a day of creation.
        const val KEEP_TASK_MS = 86_400_000L
        const val MAX_ITEMS = 32
    }
}
