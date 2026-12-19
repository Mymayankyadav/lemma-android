package io.github.mymayankyadav.lemma.browser.drive.wake

import io.github.mymayankyadav.lemma.browser.drive.workflow.*
import org.json.JSONObject

internal enum class Authorization { CURRENT, OFFLINE, ACTIVE_RUN, PAUSED, REVOKED, RECONCILE, ENDED }

/** Authenticated first-party inputs. The server deduplicates starts by task, plan, revision and slot.
 * No transport may treat a local alarm, a deep link or a saved hint as authorization. */
internal interface WakeAuthority {
    fun access(ticket: WakeTicket): Authorization
    fun start(ticket: WakeTicket): Boolean
    fun publicLookup(ticket: WakeTicket): Boolean
}

internal interface WakePlatform {
    fun currentOwner(): Boolean
    fun device(): DeviceState
    fun watch(ticket: WakeTicket): Boolean
    fun approvedLookup(ticket: WakeTicket): Boolean
    fun post(notice: WakeNotice): Boolean
    fun dismiss(key: String)
    fun schedule(delay: Long?)
}

/** Confined to one serial worker. The encrypted ledger contains hints, reasons and alert receipts only.
 * An expired item is persisted before consulting a host, including after reboot or force-stop. */
internal class WakeScheduler(
    private val ledger: WorkflowJournal,
    private val platform: WakePlatform,
    private val host: () -> WakeAuthority?,
) {
    private val rows = linkedMapOf<String, WakeItem>()
    private var last: WakeClock? = null
    private var serial = 0L

    init {
        ledger.read()?.let { saved ->
            serial = saved.number("serial")
            last = WakeClock(saved.number("wall"), saved.number("elapsed"), saved.number("boot"))
            for (row in saved.rows("items")) {
                val item = WakeItem.decode(row)
                require(rows.put(item.ticket.key, item) == null)
            }
            require(rows.size <= MAX_ITEMS)
        }
    }

    private fun save() {
        val time = checkNotNull(last)
        val next = JSONObject().put("wall", time.wall).put("elapsed", time.elapsed).put("boot", time.boot)
            .put("items", jsonArray(rows.values.map { it.encode() }))
        check(ledger.replace(serial, next))
        serial++
    }

    fun enqueue(ticket: WakeTicket): Boolean {
        if (!platform.currentOwner()) return false
        val old = rows[ticket.key]
        if (old != null) {
            val prior = old.ticket
            if (prior == ticket) return true
            if (prior.run == null || prior.binding != ticket.binding || prior.plan != ticket.plan ||
                prior.revision != ticket.revision || prior.generation != ticket.generation ||
                prior.epoch != ticket.epoch || prior.version >= ticket.version ||
                old.reason in setOf(Reason.CANCELLED, Reason.EXPIRED, Reason.WITHDRAWN)) return false
        } else if (rows.size >= MAX_ITEMS) {
            val done = rows.entries.firstOrNull { it.value.reason.finished && !it.value.reason.alert &&
                it.value.ticket.cutoff <= (last?.wall ?: 0) } ?: return false
            rows.remove(done.key)
        }
        if (old != null) platform.dismiss(ticket.key)
        rows[ticket.key] = WakeItem(ticket)
        last = platform.device().clock.advance(last)
        save()
        return true
    }

    fun cancel(key: String) {
        val old = rows[key] ?: return
        rows[key] = old.reason(Reason.CANCELLED)
        save()
        platform.dismiss(key)
    }

    fun acknowledge(key: String) {
        val old = rows[key] ?: return
        if (!platform.currentOwner() || !old.reason.alert) return
        rows[key] = old.copy(acknowledged = true)
        save()
        platform.dismiss(key)
    }

    fun erase() {
        platform.schedule(null)
        rows.keys.forEach(platform::dismiss)
        ledger.erase()
        rows.clear()
        serial = 0
        last = null
    }

    fun views(): List<WakeView> {
        if (!platform.currentOwner()) return emptyList()
        return rows.values.filter { !it.acknowledged && (!it.reason.finished || it.reason.alert) }.map { row ->
            with(row.ticket) {
                WakeView(key, task, route, row.reason, due.takeIf { !row.reason.finished && it > (last?.wall ?: 0) }, cutoff)
            }
        }
    }

    fun reconcile() {
        if (!platform.currentOwner()) return platform.schedule(null)
        val initial = platform.device()
        val now = initial.clock.advance(last)
        last = now
        if (rows.isEmpty()) return platform.schedule(null)
        for ((key, row) in rows.toMap()) {
            if (row.reason.finished) continue
            row.ticket.expired(now.wall)?.let { rows[key] = row.reason(it) }
        }
        // Several wake sources can report the same backlog. Retain only the newest already due slot.
        val due = rows.values.filter { !it.reason.finished && it.ticket.need == Need.START &&
            it.ticket.due <= now.wall && it.ticket.policy == ActivePolicy.KEEP_ONE }
        for (series in due.groupBy { Triple(it.ticket.task, it.ticket.plan, it.ticket.revision) }.values) {
            val latest = series.maxWith(compareBy<WakeItem> { it.ticket.due }.thenBy { it.ticket.slot })
            for (row in series) if (row !== latest) rows[row.ticket.key] = row.reason(Reason.REPLACED)
        }
        save()

        var delay: Long? = null
        fun earlier(millis: Long) { delay = minOf(delay ?: Long.MAX_VALUE, millis.coerceAtLeast(1)) }
        for ((key, original) in rows.toMap()) {
            if (!platform.currentOwner()) return platform.schedule(null)
            val ticket = original.ticket
            val state = platform.device()
            last = state.clock.advance(last)
            val reason = if (original.reason.finished) original.reason else evaluate(ticket, state)
            var item = original.reason(reason)
            if (item != original) {
                rows[key] = item
                save()
                if (original.announced && !item.announced) platform.dismiss(key)
            }
            val wall = checkNotNull(last).wall
            if (!reason.finished) {
                earlier(ticket.cutoff - wall)
                if (ticket.due > wall) earlier(ticket.due - wall)
                else if (reason in setOf(Reason.OFFLINE, Reason.UNAVAILABLE, Reason.WORKSPACE)) earlier(60_000L)
            }
            if (!reason.alert || item.acknowledged || !state.workflows || !state.installed) {
                if (item.announced && (!state.workflows || !state.installed)) platform.dismiss(key)
                continue
            }
            if (item.announced || !state.notifications) continue
            val quiet = state.quietUntil
            if (quiet != null && quiet > wall) {
                earlier(quiet - wall)
                continue
            }
            if (!platform.currentOwner()) return platform.schedule(null)
            // Reserve before posting. A crash can lose an alert, never its durable Inbox evidence.
            item = item.copy(announced = true)
            rows[key] = item
            save()
            if (!runCatching { platform.post(WakeNotice(key, ticket.route)) }.getOrDefault(false)) {
                rows[key] = item.copy(announced = false)
                save()
            }
        }
        platform.schedule(if (platform.currentOwner()) delay else null)
    }

    private fun blocked(ticket: WakeTicket, state: DeviceState): Reason? {
        val time = state.clock.advance(last)
        last = time
        ticket.expired(time.wall)?.let { return it }
        return when {
            !platform.currentOwner() || !state.installed -> Reason.UNAVAILABLE
            !state.workflows -> Reason.OFF
            time.wall - state.clock.wall > 5_000 -> Reason.CLOCK
            time.wall < ticket.due -> Reason.SCHEDULED
            state.idle -> Reason.DOZE
            state.restricted && !state.foreground -> Reason.RESTRICTED
            !state.online -> Reason.OFFLINE
            ticket.need == Need.OWNER -> Reason.OWNER
            ticket.need in setOf(Need.PUBLIC_LOOKUP, Need.WATCH) && !state.awake -> Reason.LOCKED
            ticket.need == Need.WATCH && !state.foreground -> Reason.WATCH
            else -> null
        }
    }

    private fun evaluate(ticket: WakeTicket, state: DeviceState): Reason {
        blocked(ticket, state)?.let { return it }
        val provider = host() ?: return Reason.UNAVAILABLE
        return try {
            when (provider.access(ticket)) {
                Authorization.PAUSED -> return Reason.PAUSED
                Authorization.ENDED -> return Reason.COMPLETE
                Authorization.OFFLINE -> return Reason.OFFLINE
                Authorization.REVOKED -> return Reason.WITHDRAWN
                Authorization.RECONCILE -> return Reason.RECONCILE
                Authorization.ACTIVE_RUN -> return if (ticket.need == Need.START && ticket.policy == ActivePolicy.SKIP)
                    Reason.SKIPPED else Reason.WORKSPACE
                Authorization.CURRENT -> Unit
            }
            // A network check can straddle a lock, a deadline, Stop or a change of account.
            blocked(ticket, platform.device())?.let { return it }
            if (provider !== host()) return Reason.UNAVAILABLE
            when (ticket.need) {
                Need.START -> if (provider.start(ticket)) Reason.COMPLETE else Reason.OFFLINE
                Need.WATCH -> if (platform.watch(ticket)) Reason.COMPLETE else Reason.WATCH
                Need.PUBLIC_LOOKUP -> if (platform.approvedLookup(ticket) && provider.publicLookup(ticket))
                    Reason.COMPLETE else Reason.LOOKUP
                Need.OWNER -> Reason.OWNER
                Need.WORKSPACE -> Reason.WORKSPACE // OS-L71 owns pickup. Never start a second host here.
            }
        } catch (_: Exception) { Reason.UNAVAILABLE }
    }

    private companion object { const val MAX_ITEMS = 256 }
}

/** A42 rechecks the active Drive binding and its lease. An alarm cannot resume a paused cursor. */
internal fun tickVisible(
    ticket: WakeTicket, run: String, binding: WorkflowBinding, live: LiveWorkflow?, runner: WorkflowRunner,
    personalGrantAgeMs: Long? = null,
): Boolean = synchronized(runner) {
    if (ticket.need != Need.WATCH || ticket.run != run || ticket.binding != binding.pin() ||
        ticket.task != binding.task || ticket.generation != binding.generation || live == null ||
        live.binding != binding || live.serviceVersion != ticket.version || live.epoch != ticket.epoch ||
        live.ownerPaused || !live.workflows || !live.runtime || !live.visibleWatch || !live.ownerPresent ||
        !live.activeDevice || live.selectedCount != 1) return@synchronized false
    if (binding.profile == "personal" && (personalGrantAgeMs == null ||
        personalGrantAgeMs !in 0L until 15 * 60_000L)) return@synchronized false
    val state = runner.status() ?: return@synchronized false
    if (state.stamp != RunStamp(run, ticket.revision, ticket.epoch, ticket.version) ||
        state.awaitingCommit || state.stopPending || state.state !in setOf("waiting", "running", "pending")) return@synchronized false
    runner.tick()
}
