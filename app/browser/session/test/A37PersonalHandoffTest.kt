package io.github.mymayankyadav.lemma.browser

import org.lemma.browser.shell.profiles.OneUsePersonalUrl
import org.lemma.browser.shell.profiles.TabTransferOrigin

object A37PersonalHandoffTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val location = "https://example.org/page?q=trip#itinerary"
        val binderValue = OneUsePersonalUrl(location, 10_000L)
        check(binderValue.take(9_999L) == location && binderValue.take(9_999L) == null)
        check(OneUsePersonalUrl(location, 10_000L).take(10_000L) == null)
        val lineage = TabTransferOrigin("tab-2", 1)
        val reports = mutableListOf<Boolean>()
        fun newTicket() = PersonalOpen(location, lineage, 200L) { reports.add(it) }
        val first = newTicket()
        check(first.select(10_199L) { url, opener ->
            check(url == location && opener == lineage)
            check(!first.select(10_199L) { _, _ -> error("re-entry") })
            true
        })
        check(!first.select(10_199L) { _, _ -> error("replay") })
        first.cancel()
        val late = newTicket()
        check(!late.select(10_200L) { _, _ -> error("late launch") })
        check(!late.select(300L) { _, _ -> error("clock rollback") })
        val closed = newTicket()
        closed.cancel()
        check(!closed.select(300L) { _, _ -> error("abandoned ticket") })
        check(!newTicket().select(300L) { _, _ -> false })
        check(!newTicket().select(300L) { _, _ -> throw IllegalArgumentException() })
        val blank = PersonalOpen<String>("about:blank", null, 100L) { reports.add(it) }
        check(blank.select(100L) { address, opener -> address == "about:blank" && opener == null })
        check(reports == listOf(true, false, false, false, false, true))
        println("A37_PERSONAL_HANDOFF_PASS")
    }
}
