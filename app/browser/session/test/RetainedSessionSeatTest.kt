package io.github.mymayankyadav.lemma.browser.session

import java.util.concurrent.CompletableFuture

/** Exercises the main-thread seat coordinator with a mutable document and controlled guard acknowledgments. */
internal object RetainedSessionSeatTest {
    fun runAll() {
        resumesTheSameLivePageAfterGuardRefresh()
        failedGuardRefreshLeavesThePageParked()
        outdatedAcknowledgmentCannotInterfereWithFreshResume()
        authorityLostDuringRefreshParksTheSamePage()
        closeDisposesOnceAndRejectsLateAcknowledgment()
        println("A8_RETAINED_SESSION_SEAT_PASS")
    }

    private fun resumesTheSameLivePageAfterGuardRefresh() {
        val fixture = Fixture()
        val originalDraft = fixture.page.draft
        fixture.seat.pause()
        check(fixture.parked.single() === fixture.page)

        val acknowledged = CompletableFuture<Unit>()
        val freshAuthorization = Any()
        var currentAuthorization = Any()
        val hasFreshAuthorization = { currentAuthorization === freshAuthorization }
        check(fixture.resume(acknowledged, hasFreshAuthorization).isCompletedExceptionally && fixture.refreshes == 0)
        currentAuthorization = freshAuthorization
        val resumed = fixture.resume(acknowledged, hasFreshAuthorization) { page ->
            check(currentAuthorization === freshAuthorization)
            check(page === fixture.page && page.draft === originalDraft)
            check(page.address == "/selected/following" && page.draft.toString() == "Draft from the owner")
        }
        check(fixture.refreshes == 1 && fixture.activated.isEmpty() && !resumed.isDone) {
            "The retained seat activated before its guard was acknowledged"
        }
        fixture.page.address = "/selected/following"
        fixture.page.draft.append(" from the owner")
        acknowledged.complete(Unit)

        resumed.join()
        check(fixture.activated.single() === fixture.page && fixture.disposed.isEmpty())
        fixture.seat.close()
    }

    private fun failedGuardRefreshLeavesThePageParked() {
        val fixture = Fixture()
        fixture.seat.pause()
        val acknowledged = CompletableFuture<Unit>()
        val resumed = fixture.resume(acknowledged)
        acknowledged.completeExceptionally(IllegalStateException("Guard could not refresh"))
        check(resumed.isCompletedExceptionally && fixture.activated.isEmpty())
        check(fixture.parked.size == 2 && fixture.parked.all { it === fixture.page } && fixture.disposed.isEmpty())
        fixture.seat.close()
    }

    private fun outdatedAcknowledgmentCannotInterfereWithFreshResume() {
        val fixture = Fixture()
        fixture.seat.pause()
        val outdatedAck = CompletableFuture<Unit>()
        val outdated = fixture.resume(outdatedAck)
        fixture.seat.pause()
        val freshAck = CompletableFuture<Unit>()
        val fresh = fixture.resume(freshAck)
        val parksBeforeAck = fixture.parked.size

        outdatedAck.complete(Unit)
        check(outdated.isCompletedExceptionally && !fresh.isDone && fixture.activated.isEmpty()) {
            "An outdated acknowledgment affected the newer resume"
        }
        check(fixture.parked.size == parksBeforeAck) { "An outdated acknowledgment parked the newer attempt" }
        freshAck.complete(Unit)
        fresh.join()
        check(fixture.activated.single() === fixture.page)
        fixture.seat.close()
    }

    private fun authorityLostDuringRefreshParksTheSamePage() {
        val fixture = Fixture()
        fixture.seat.pause()
        var current = true
        val acknowledged = CompletableFuture<Unit>()
        val outdated = fixture.resume(acknowledged, { current })
        current = false
        acknowledged.complete(Unit)
        check(outdated.isCompletedExceptionally && fixture.activated.isEmpty())
        check(fixture.parked.size == 2 && fixture.parked.last() === fixture.page) {
            "A guard acknowledgment after authority was lost left the page unparked"
        }

        val freshAck = CompletableFuture<Unit>()
        val fresh = fixture.resume(freshAck)
        check(!fresh.isDone) { "The stale owner request prevented a fresh explicit resume" }
        freshAck.complete(Unit)
        fresh.join()
        check(fixture.activated.single() === fixture.page)
        fixture.seat.close()
    }

    private fun closeDisposesOnceAndRejectsLateAcknowledgment() {
        val fixture = Fixture()
        fixture.seat.pause()
        val acknowledged = CompletableFuture<Unit>()
        val resumed = fixture.resume(acknowledged)
        fixture.seat.close()
        fixture.seat.close()
        fixture.seat.pause()
        acknowledged.complete(Unit)
        check(resumed.isCompletedExceptionally && fixture.activated.isEmpty())
        check(fixture.disposed.single() === fixture.page && fixture.parked.single() === fixture.page)
        check(fixture.resume(CompletableFuture()).isCompletedExceptionally && fixture.refreshes == 1) {
            "A closed seat could still request a guard refresh"
        }
    }

    private class Page(var address: String = "/selected", val draft: StringBuilder = StringBuilder("Draft"))

    private class Fixture {
        val page = Page()
        val parked = mutableListOf<Page>()
        val disposed = mutableListOf<Page>()
        val activated = mutableListOf<Page>()
        var refreshes = 0
        val seat = RetainedSessionSeat(page, { parked += it }, { disposed += it })

        fun resume(acknowledged: CompletableFuture<Unit>, current: () -> Boolean = { true },
                   activatedWith: (Page) -> Unit = {}): CompletableFuture<Unit> = seat.resume(current, {
            refreshes++
            acknowledged
        }) {
            activatedWith(it)
            activated += it
            true
        }
    }
}
