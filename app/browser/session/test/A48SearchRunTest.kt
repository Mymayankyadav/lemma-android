package io.github.mymayankyadav.lemma.browser.drive.workflow

/** A48 resolves through the A42 device port. A discovery alone must never open a lease or start a run. */
object A48SearchRunTest {
    @JvmStatic fun main(args: Array<String>) {
        val sample = SearchRun("test-task", "aabbccdd-0000-4000-8000-000000000001")
        check(sample.returnPath == "/life?section=workflows&task=test-task&run=aabbccdd-0000-4000-8000-000000000001")
        for (invalid in listOf("short", "https://other.invalid", "valid-id&approve=1", "taken path", "a".repeat(97))) {
            check(runCatching { sample.copy(task = invalid) }.isFailure)
        }
        for (invalid in listOf("", "1-2-3-4-5", sample.run.uppercase(), sample.run + "&run=1")) {
            check(runCatching { sample.copy(run = invalid) }.isFailure)
        }
        NativeHarness().use { h ->
            val target = SearchRunCheck(SearchRun(h.seat.task, h.run), h.seat, h.now)
            fun blocked(seat: WorkflowSeat? = h.seat, owner: String = h.seat.owner, visible: Boolean = true,
                        now: Long = h.now) = target.refusal(owner, seat, visible, now)
            check(blocked() == null)
            check(blocked(owner = h.id()) == RunBlock.OWNER)
            check(blocked(h.seat.copy(owner = h.id())) == RunBlock.OWNER)
            check(blocked(h.seat.copy(tab = "changed_tab")) == RunBlock.TAB)
            check(blocked(h.seat.copy(tabVersion = 2)) == RunBlock.TAB)
            check(blocked(h.seat.copy(generation = 3)) == RunBlock.STALE)
            check(blocked(h.seat.copy(device = h.id())) == RunBlock.STALE)
            check(blocked(h.seat.copy(session = h.id())) == RunBlock.STALE)
            check(blocked(now = h.now + 60_000) == RunBlock.STALE)
            check(blocked(visible = false) == RunBlock.LOCK)
            check(blocked(null) == RunBlock.PHONE)
            check(h.operations.isEmpty())
            val offered = checkNotNull(target.match(h.discovery.list()))
            check(target.match(emptyList()) == null)
            check(target.match(listOf(offered, offered)) == null)
            check(target.match(listOf(offered.copy(run = h.id()))) == null)
            check(target.fresh(offered, listOf(offered.copy(version = 1))) == null)
            check(target.fresh(offered, listOf(offered.copy(epoch = 1))) == null)
            check(target.fresh(offered, listOf(offered.copy(revision = offered.revision + 1))) == null)
            check(target.fresh(offered, listOf(offered.copy(state = "needs_reconciliation"))) == null)
            val selected = checkNotNull(target.fresh(offered, h.discovery.list()))
            check(selected !== offered && selected == offered)
            check(h.operations.all { it == "workflow_list" })
            check(h.discovery.select(selected, h.journal::read) != null)
            check(h.discovery.select(selected, h.journal::read) == null)
            check(h.operations.count { it == "workflow_claim" } == 1)
        }
        NativeHarness().use { h ->
            val checkRun = SearchRunCheck(SearchRun(h.seat.task, h.run), h.seat, h.now)
            val row = checkNotNull(checkRun.match(h.discovery.list()))
            h.present = false
            check(h.discovery.select(row, h.journal::read) == null)
            check("workflow_claim" !in h.operations)
        }
        NativeHarness().use { h ->
            h.start()
            h.present = false
            h.runner.retire()
            check(h.runner.stop())
            check(h.journal.read()!!.getBoolean("stop_pending"))
            check(h.runner.status()?.state == "stopped")
            check(h.receipts.isEmpty())
        }
        println("A48 passed identifier, profile, tab, generation, session, expiry, lock, stale choice, duplicate and offline Stop checks")
    }
}
