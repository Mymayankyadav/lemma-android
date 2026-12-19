package io.github.mymayankyadav.lemma.browser.activity.ledger

import java.net.IDN
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.json.JSONObject

internal const val DAY_MS = 86_400_000L
internal const val MAX_GAP_MS = 15_000L
internal const val RETAIN_CLOSED_DAYS = 31L
internal const val MAX_SITES = 32
internal const val MAX_SAFE = 9_007_199_254_740_991L

internal data class SiteClock(val wall: Long, val elapsed: Long, val boot: Long) {
    init { require(wall in 0..MAX_SAFE && elapsed in 0..MAX_SAFE && boot >= 0) }
    fun date(zone: ZoneId) = day(wall, zone)
}

internal fun day(wall: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(wall).atZone(zone).toLocalDate()
internal fun LocalDate.midnight(zone: ZoneId) = atStartOfDay(zone).toInstant().toEpochMilli()
internal fun JSONObject.strictLong(key: String) = (get(key) as Number).also {
    require(it is Long || it is Int)
}.toLong().also { require(it in 0..MAX_SAFE) }

internal data class SiteOwner(val owner: String, val session: String) {
    init { require(owner.isNotBlank() && session.isNotBlank()) }
}

/** Only the explicit on-device selection and Kit binding handle a hostname. Never log this object. */
internal class Selection(
    val alias: Long, input: String, val zone: ZoneId, val subdomains: Boolean, val visits: Boolean, val active: Boolean,
) {
    val hostname = normalized(input)
    val name get() = "site_$alias"
    init {
        require(alias in 1..MAX_SAFE && (visits || active))
        require(!subdomains || ('.' in hostname && !hostname.all { it in '0'..'9' || it == '.' }))
    }
    fun includes(measure: Measure) = if (measure == Measure.VISITS) visits else active

    private fun normalized(text: String): String {
        require(text.length in 1..1024 && text.none { it.isWhitespace() || it in "/:@?#%[]\\" })
        val host = IDN.toASCII(text, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT).removeSuffix(".")
        require(host.length in 1..253 && host.split('.').all { it.length in 1..63 })
        require(host !in setOf("new-tab.lemma.invalid", "blank-tab.lemma.invalid"))
        if (host.all { it.isDigit() || it == '.' }) {
            val parts = host.split('.')
            require(parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it })
        }
        return host
    }
}

internal enum class Measure(val id: String, val unit: String) {
    VISITS("site.visits", "count"), ACTIVE("site.active_seconds", "seconds")
}

/** OS-L75's ten-field scope. No implicit widening of date, source, use or receiving placement. */
internal data class SiteScope(
    val measure: Measure, val alias: String, val start: LocalDate, val end: LocalDate, val zone: ZoneId,
    val window: String, val purpose: String, val placement: String, val binding: String,
) {
    init {
        require(alias.matches(Regex("site_[1-9][0-9]{0,15}")) && binding.matches(Regex("[0-9a-f]{64}")))
        val days = ChronoUnit.DAYS.between(start, end)
        require(window == "day" && days == 1L || window == "week" && days == 7L ||
            window == "rolling" && days in 1..31)
        require(purpose in setOf("goal", "workflow", "widget"))
        require(placement in setOf("goal", "run", "tutor", "today", "notification"))
        require(zone.id.length <= 64 && zone.id in ZoneId.getAvailableZoneIds())
    }

    companion object {
        fun parse(input: JSONObject): SiteScope {
            require(input.length() == 10)
            fun string(key: String) = input.get(key) as String
            fun date(key: String): LocalDate {
                val value = string(key)
                require(value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
                return LocalDate.parse(value)
            }
            val measure = Measure.entries.single { it.id == string("measure_id") && it.unit == string("unit") }
            return SiteScope(measure, string("alias"), date("start_on"), date("end_on"), ZoneId.of(string("zone")),
                string("window"), string("purpose"), string("placement"), string("binding"))
        }
    }
}

internal data class SiteSummary(val visits: Long, val activeSeconds: Long, val partial: Boolean)

/** Projection deliberately excludes even the opaque alias and local grant. */
internal fun blocked(coverage: String) = JSONObject().put("coverage", coverage)
internal fun measured(measure: Measure, value: Long, at: Long, version: String) =
    JSONObject().put("coverage", "complete").put("unit", measure.unit).put("value", value)
        .put("as_of", at).put("version", version)

internal data class SiteAccess(
    val owner: SiteOwner, val scope: SiteScope, val expires: Long, val untilElapsed: Long, val boot: Long,
    val share: Boolean,
) {
    fun live(now: SiteClock) = now.boot == boot && now.elapsed < untilElapsed && now.wall < expires
}

internal data class WindowState(
    val personal: Boolean, val selected: Boolean, val visible: Boolean, val focused: Boolean, val unlocked: Boolean,
) {
    fun eligible() = personal && selected && visible && focused && unlocked
}

internal sealed interface LocalSignal {
    val alias: Long
    data class Visit(override val alias: Long, val at: Long) : LocalSignal
    data class Active(override val alias: Long, val from: Long, val until: Long) : LocalSignal
    data class Gap(override val alias: Long, val from: Long, val until: Long) : LocalSignal
}
