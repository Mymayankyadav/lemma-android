package io.github.mymayankyadav.lemma.browser

import android.content.Intent
import org.lemma.browser.shell.profiles.OneUsePersonalUrl
import org.lemma.browser.shell.profiles.SwitchDestination
import org.lemma.browser.shell.profiles.SwitchVote
import org.lemma.browser.shell.profiles.TabTransferOrigin

object A37PersonalHandoffTest {
    @JvmStatic
    fun main(args: Array<String>) {
        // Exercise both production boundaries before the one-use URL is read.
        val sourceKey = "org.lemma.browser.personalHandoff"
        val ticketKey = "io.github.mymayankyadav.lemma.browser.PERSONAL_TICKET"
        check(PersonalHandoffPayload.SOURCE.accepts(setOf(sourceKey)))
        check(PersonalHandoffPayload.TICKET.accepts(setOf(ticketKey)))
        check(!PersonalHandoffPayload.SOURCE.accepts(setOf(ticketKey)))
        check(!PersonalHandoffPayload.TICKET.accepts(setOf(sourceKey)))
        for (payload in PersonalHandoffPayload.entries) {
            check(!payload.accepts(emptySet()))
            check(!payload.accepts(setOf(sourceKey, ticketKey)))
            for (extra in listOf(Intent.EXTRA_REFERRER, Intent.EXTRA_REFERRER_NAME, Intent.EXTRA_TITLE)) {
                check(!payload.accepts(setOf(payload.key, extra)))
            }
        }
        val location = "https://example.org/page?q=trip#itinerary"
        val binderValue = OneUsePersonalUrl(location, 10_000L)
        check(binderValue.take(9_999L) == location && binderValue.take(9_999L) == null)
        check(OneUsePersonalUrl(location, 10_000L).take(10_000L) == null)
        val lineage = TabTransferOrigin("tab-2", 1)
        val reports = mutableListOf<Boolean>()
        fun newTicket() = PersonalOpen(200L, { location to lineage }) { _, selected -> reports.add(selected) }
        val first = newTicket()
        check(first.select(10_199L) { (url, opener) ->
            check(url == location && opener == lineage)
            check(!first.select(10_199L) { _ -> error("re-entry") })
            true
        })
        check(!first.select(10_199L) { _ -> error("replay") })
        first.cancel()
        val late = newTicket()
        check(!late.select(10_200L) { _ -> error("late launch") })
        check(!late.select(300L) { _ -> error("clock rollback") })
        val closed = newTicket()
        closed.cancel()
        check(!closed.select(300L) { _ -> error("abandoned ticket") })
        check(!newTicket().select(300L) { _ -> false })
        check(!newTicket().select(300L) { _ -> throw IllegalArgumentException() })
        val blank = PersonalOpen(100L, { "about:blank" to null as TabTransferOrigin? }) { _, selected -> reports.add(selected) }
        check(blank.select(100L) { (address, opener) -> address == "about:blank" && opener == null })
        check(reports == listOf(true, false, false, false, false, true))
        // Receiver starts just before the original Binder deadline. The cold
        // Personal shell gains focus later while its local ticket is still valid.
        val source = OneUsePersonalUrl(location, 10_000L)
        var reads = 0
        var selected = true
        val deferred = PersonalOpen(9_950L, { reads++; source.take(10_001L) }) { _, ok -> selected = ok }
        check(reads == 0 && deferred.valid(10_001L))
        check(!deferred.select(10_001L) { error("source deadline extended") })
        check(!selected && reads == 1)
        check(!deferred.select(10_002L) { error("replayed expired source") } && reads == 1)
        // A failed or reentrant Binder READ consumes the ticket before invoking the source.
        var failures = 0
        var readsWhileBroken = 0
        var replayOpened = false
        lateinit var broken: PersonalOpen<String>
        broken = PersonalOpen(200L, {
            readsWhileBroken++
            broken.select(201L) { replayOpened = true; true }
            broken.cancel()
            throw IllegalStateException("abandoned source")
        }) { request, ok ->
            check(request == null && !ok)
            failures++
        }
        check(!broken.select(201L) { error("malformed source opened a tab") })
        check(!broken.select(202L) { error("malformed source was replayed") })
        broken.cancel()
        check(failures == 1 && readsWhileBroken == 1 && !replayOpened)
        pendingSwitch(9_999L, true)
        pendingSwitch(10_000L, false)
        println("A37_PERSONAL_HANDOFF_PASS")
    }

    /** The host can reserve a blank while the source still has to confirm retirement. */
    private fun pendingSwitch(replyAt: Long, expected: Boolean) {
        var now = 9_998L
        var vote: SwitchVote? = null
        val destination = SwitchDestination(10_000L, { now }) { reply -> vote = reply; true }
        val published = mutableListOf<Boolean>()
        val ticket = PersonalOpen(9_950L, { destination }) { _, admitted -> check(admitted) }
        check(ticket.select(now) { request ->
            request.admit stage@{ deadline ->
                check(deadline == 10_000L)
                return@stage { commit -> published.add(commit?.invoke() == true) }
            }
        })
        check(published.isEmpty())
        check(!ticket.select(now) { error("reservation replayed") })
        now = replyAt
        val votes = mutableListOf<Boolean>()
        val reply = checkNotNull(vote)
        reply { ready -> votes.add(ready); ready }
        reply { error("second source vote") }
        check(votes == listOf(expected) && published == listOf(expected))
    }
}
