package io.github.mymayankyadav.lemma.browser.activity.ledger

import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** The only durable measure row. Missing activity within a fully covered day is zero. */
internal class DayTotal(
    var visits: Long = 0, var millis: Long = 0, var partial: Boolean = false,
)

/** The seed is a local random value fixed for the life of the selection. It never leaves the phone on its own. */
internal class SiteBuckets(
    val choice: Selection, val enabledAt: Long, var pausedAt: Long? = null,
    val seed: String = UUID.randomUUID().toString(),
) {
    val days = sortedMapOf<LocalDate, DayTotal>()
    private val zone get() = choice.zone
    /** The day of the last use, and the day on which the device clock was set back until that day comes again. */
    var seen: LocalDate = day(enabledAt, zone)
    var interrupted: LocalDate? = null
    private data class Span(val from: Long, val until: Long)
    private val spans = mutableListOf<Span>()
    private val visits = mutableSetOf<Pair<Long, Long>>()

    /** Keep just enough in memory to union one late heartbeat from another visible window. */
    fun prune(clock: SiteClock): Boolean {
        val limit = clock.elapsed - MAX_GAP_MS * 2
        spans.removeAll { it.until <= limit }
        visits.removeAll { it.second < limit }
        val today = clock.date(zone)
        val changed = follow(today)
        val ahead = days.tailMap(today.plusDays(1)).keys.drop(RETAIN_CLOSED_DAYS.toInt() + 1).toSet()
        return days.keys.removeAll { it < today.minusDays(RETAIN_CLOSED_DAYS) || it in ahead } || changed
    }

    /** A clock that was set back does not end later days. Their rows wait for the date to return, and every
     * day that the wrong clock touched, or whose row had already expired, stays incomplete. */
    private fun follow(today: LocalDate): Boolean {
        val first = today.minusDays(RETAIN_CLOSED_DAYS)
        var changed = today != seen
        if (today < seen) {
            changed = incomplete(seen, seen) || changed
            changed = incomplete(first, minOf(today, seen.minusDays(RETAIN_CLOSED_DAYS + 1))) || changed
            // A second change does not shorten the wait for the later day.
            interrupted = interrupted?.takeIf { it > seen && it <= today.plusDays(RETAIN_CLOSED_DAYS) } ?: seen
        }
        seen = today
        val since = interrupted ?: return changed
        if (today >= since) {
            incomplete(maxOf(since, first), today)
            interrupted = null
            return true
        }
        // This day may already have been counted once. Beyond the retention limit no kept day is touched again.
        return since <= today.plusDays(RETAIN_CLOSED_DAYS) && incomplete(today, today) || changed
    }

    private fun incomplete(from: LocalDate, last: LocalDate): Boolean {
        var date = from
        var changed = false
        while (date <= last) {
            val row = days.getOrPut(date, ::DayTotal)
            changed = changed || !row.partial
            row.partial = true
            date = date.plusDays(1)
        }
        return changed
    }

    fun resetRecent() {
        spans.clear()
        visits.clear()
    }

    fun visit(window: Long, at: Long, stamp: Long) {
        if (!choice.visits || stamp < enabledAt || !visits.add(window to at)) return
        val bucket = days.getOrPut(day(stamp, zone), ::DayTotal)
        bucket.visits++
    }

    fun active(from: Long, until: Long, wallBase: Long) {
        if (!choice.active) return
        var start = maxOf(from, enabledAt - wallBase)
        if (start >= until) return
        for (span in spans) {
            if (span.until <= start) continue
            if (span.from >= until) break
            if (span.from > start) split(start + wallBase, span.from + wallBase)
            start = maxOf(start, span.until)
            if (start >= until) break
        }
        if (start < until) split(start + wallBase, until + wallBase)
        var left = from
        var right = until
        val iterator = spans.iterator()
        while (iterator.hasNext()) {
            val other = iterator.next()
            if (other.from > right || other.until < left) continue
            left = minOf(left, other.from)
            right = maxOf(right, other.until)
            iterator.remove()
        }
        spans += Span(left, right)
        spans.sortBy { it.from }
    }

    private fun split(start: Long, end: Long) {
        var at = start
        while (at < end) {
            val date = day(at, zone)
            val next = minOf(end, date.plusDays(1).midnight(zone))
            check(next > at)
            days.getOrPut(date, ::DayTotal).millis += next - at
            at = next
        }
    }

    /** Gaps and pause spans carry no measured duration. Never iterate years after a clock correction. */
    fun gap(start: Long, end: Long, now: SiteClock) {
        val today = now.date(zone)
        incomplete(maxOf(day(minOf(start, end), zone), today.minusDays(RETAIN_CLOSED_DAYS)),
            minOf(day(maxOf(start, end - 1), zone), today))
    }

    fun read(scope: SiteScope, now: SiteClock): JSONObject {
        if (scope.zone != zone || scope.alias != choice.name || !choice.includes(scope.measure)) return blocked("denied")
        val today = now.date(zone)
        if (pausedAt != null || scope.start < today.minusDays(RETAIN_CLOSED_DAYS) ||
            scope.start.midnight(zone) < enabledAt || scope.end > today.plusDays(1)) return blocked("partial")
        var date = scope.start
        var value = 0L
        while (date < scope.end) {
            val row = days[date]
            if (row?.partial == true || date.midnight(zone) >= date.plusDays(1).midnight(zone)) return blocked("partial")
            if (row != null) value += if (scope.measure == Measure.VISITS) row.visits else row.millis
            date = date.plusDays(1)
        }
        if (scope.measure == Measure.ACTIVE) value /= 1000
        return measured(scope.measure, value, now.wall, version(scope, value))
    }

    /** Names one answer for one measure and period. Activity outside that period, or in the other measure, leaves it unchanged. */
    private fun version(scope: SiteScope, value: Long): String {
        val answer = listOf(seed, scope.measure.id, scope.start, scope.end, zone.id, value).joinToString("|")
        return MessageDigest.getInstance("SHA-256").digest(answer.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
    }

    /** The local owner can see provisional counts with a visible coverage warning. Broker reads stay strict. */
    fun today(now: SiteClock): SiteSummary {
        val date = now.date(zone)
        val row = days[date]
        return SiteSummary(row?.visits ?: 0L, (row?.millis ?: 0L) / 1000,
            pausedAt != null || row?.partial == true || date.midnight(zone) < enabledAt)
    }

    fun totals() = JSONArray().apply {
        for ((date, item) in days) {
            put(JSONObject().put("alias", choice.alias).put("day", date.toString()).put("visits", item.visits)
                .put("millis", item.millis).put("partial", item.partial))
        }
    }
}
