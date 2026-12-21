package io.github.mymayankyadav.lemma.browser.activity.ledger

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.UUID
import javax.crypto.AEADBadTagException
import org.json.JSONObject
import kotlin.math.abs

internal data class WindowGrant(val id: Long, val revision: Long)
/** Local settings only. Do not serialize, log, or return this selection to a measure requester. */
internal class LocalStatus(val alias: String, val selectedHost: String, val zone: String, val visits: Boolean, val active: Boolean,
    val paused: Boolean, val today: SiteSummary)

/** Confined to one app writer. The only clock used for duration and grant lifetime is elapsed realtime. */
internal class SiteLedger(
    private val vault: SiteVault, private val clock: () -> SiteClock,
    private val enabled: () -> Boolean = { false }, private val installed: () -> Boolean = { false },
) {
    private var owner: SiteOwner? = null
    private val sources = linkedMapOf<Long, SiteBuckets>()
    private val grants = mutableMapOf<String, SiteAccess>()
    /** Erase-only rights. A session replacement or feature loss ends every read, never the owner's removal. */
    private val removals = mutableMapOf<String, SiteAccess>()
    private class Attendance(var started: Long, var last: Long, var visible: Boolean = true)
    private val windows = mutableMapOf<Long, Attendance>()
    private var anchor: SiteClock? = null
    private var last: SiteClock? = null
    private var nextWindow = 0L
    var revision = 1L
        private set

    fun identity() = owner
    fun available() = owner != null && enabled() && installed()

    /** A process restart restores one account. A live owner change erases the previous account first. */
    fun session(next: SiteOwner?) {
        if (next == null) { erase(); owner = null; return }
        if (next == owner) { retire(); return }
        if (owner != null && owner?.owner != next.owner) erase()
        fence()
        val now = clock()
        val restored = try {
            val row = vault.read()
            when {
                row == null -> null
                row.getString("owner") != vault.ownerKey(next.owner) -> { vault.erase(); null }
                else -> vault.restore(row, now)
            }
        } catch (failure: Exception) {
            // Adopt nobody on this attempt. A file that fails its integrity or format checks belongs to no
            // known owner, so remove it. A storage or key-store fault leaves it for the next attempt.
            owner = null
            sources.clear()
            val fault = failure is IOException || failure is ProviderException ||
                failure is GeneralSecurityException && failure !is AEADBadTagException
            if (!fault) vault.erase()
            throw failure
        }
        owner = next
        sources.clear()
        if (restored != null) {
            sources.putAll(restored)
            save()
        }
        anchor = now
        last = now
    }

    /** The same account announced again ends every window lease. Time past a lease's last heartbeat was not observed. */
    private fun retire() {
        if (windows.isEmpty()) return
        val now = sample()
        val lapsed = windows.values.filter { it.visible && now.elapsed - it.last > MAX_GAP_MS }.minOfOrNull { it.last }
        if (lapsed != null) {
            val from = checkNotNull(anchor).let { it.wall + (lapsed - it.elapsed) }
            sources.values.filter { it.pausedAt == null }.forEach { it.gap(from, now.wall, now) }
        }
        revision++
        windows.clear()
        save()
    }

    fun consent(site: Selection): Boolean {
        if (!available() || sources.size >= MAX_SITES || site.alias in sources ||
            sources.values.any { it.choice.hostname == site.hostname }) return false
        val now = sample()
        fence()
        removals.values.removeAll { it.scope.alias == site.name }
        sources[site.alias] = SiteBuckets(site, now.wall)
        save()
        return true
    }

    fun choices(): List<Selection> = if (available())
        sources.values.filter { it.pausedAt == null }.map { it.choice } else emptyList()

    fun status(): List<LocalStatus> {
        if (owner == null) return emptyList()
        val now = sample()
        return sources.values.map {
            val selected = it.choice
            LocalStatus(selected.name, selected.hostname, selected.zone.id, selected.visits, selected.active,
                it.pausedAt != null, it.today(now))
        }
    }

    fun pause(alias: String, pause: Boolean): Boolean {
        val record = source(alias) ?: return false
        if (!pause && !available()) return false
        if ((record.pausedAt != null) == pause) return true
        val now = sample()
        fence()
        if (pause) record.pausedAt = now.wall else {
            record.gap(checkNotNull(record.pausedAt), now.wall, now)
            record.pausedAt = null
        }
        save()
        return true
    }

    fun revoke(alias: String): Boolean {
        val record = source(alias) ?: return false
        fence()
        removals.values.removeAll { it.scope.alias == alias }
        sources.remove(record.choice.alias)
        save()
        return true
    }

    /** A history deletion clears even paused sources, pending reads and local matching preferences. */
    fun erase() {
        fence()
        removals.clear()
        sources.clear()
        vault.erase()
    }

    private fun source(alias: String) = sources.values.singleOrNull { it.choice.name == alias }

    private fun fence() {
        revision++
        windows.clear()
        grants.clear()
        sources.values.forEach(SiteBuckets::resetRecent)
    }

    fun open(state: WindowState): WindowGrant? {
        if (!state.eligible() || choices().isEmpty()) return null
        val now = sample()
        val grant = WindowGrant(++nextWindow, revision)
        windows[grant.id] = Attendance(now.elapsed, now.elapsed)
        save()
        return grant
    }

    /** Keep Kit's committed match across blur, with no interval or heartbeat open in the vault. */
    fun blur(window: WindowGrant) {
        val value = windows[window.id] ?: return
        if (window.revision != revision || !value.visible) return
        value.visible = false
        save()
    }

    fun resume(window: WindowGrant, state: WindowState, at: Long): Boolean {
        if (window.revision != revision || !state.eligible() || !available()) return false
        val now = sample()
        val value = windows[window.id] ?: return false
        if (at !in 0..now.elapsed || value.visible) return false
        // A previous writer job can finish after the UI thread has already regained focus.
        value.started = maxOf(at, value.last)
        value.last = value.started
        value.visible = true
        save()
        return true
    }

    /** Losing a previously granted collection capability needs an explicit local resume. */
    fun unavailable() {
        val open = sources.values.filter { it.pausedAt == null }
        if (open.isEmpty()) return
        val now = sample()
        fence()
        for (source in open) source.pausedAt = now.wall
        save()
    }

    fun close(window: WindowGrant) {
        if (window.revision == revision && windows.remove(window.id) != null) save()
    }

    fun heartbeat(window: WindowGrant, state: WindowState): Boolean = observe(window, state, null)

    fun observe(window: WindowGrant, state: WindowState, signal: LocalSignal?): Boolean {
        if (window.revision != revision || window.id !in windows) return false
        if (!state.eligible() || !available()) { close(window); return false }
        val now = sample()
        if (window.revision != revision) return false
        val attendance = windows.getValue(window.id)
        if (!attendance.visible) return false
        val prior = attendance.last
        val base = checkNotNull(anchor).let { it.wall - it.elapsed }
        if (now.elapsed - prior > MAX_GAP_MS) {
            sources.values.filter { it.pausedAt == null }.forEach { it.gap(base + prior, now.wall, now) }
        }
        attendance.last = now.elapsed
        if (signal != null) {
            val source = sources[signal.alias]?.takeIf { it.pausedAt == null } ?: return false
            when (signal) {
                is LocalSignal.Visit -> {
                    if (signal.at < attendance.started || signal.at > now.elapsed || now.elapsed - signal.at > MAX_GAP_MS) return false
                    source.visit(window.id, signal.at, signal.at + base)
                }
                is LocalSignal.Active -> {
                    if (signal.from < 0 || signal.until <= signal.from || signal.until > now.elapsed) return false
                    if (signal.until <= attendance.started) return false
                    val from = maxOf(signal.from, attendance.started)
                    if (signal.until - from > MAX_GAP_MS || now.elapsed - signal.until > MAX_GAP_MS) {
                        source.gap(base + from, base + signal.until, now)
                    } else source.active(from, signal.until, base)
                }
                is LocalSignal.Gap -> {
                    if (signal.from < 0 || signal.until <= signal.from || signal.until > now.elapsed) return false
                    if (signal.until <= attendance.started) return false
                    source.gap(base + maxOf(signal.from, attendance.started), base + signal.until, now)
                }
            }
        }
        save()
        return true
    }

    /** Approving collection, reading a measure and sharing an aggregate are separate owner decisions. */
    fun approve(user: SiteOwner, scope: SiteScope, expires: Long, confirmed: Boolean, share: Boolean = false): String? {
        if (!confirmed || !available() || owner != user) return null
        val now = sample()
        val item = source(scope.alias) ?: return null
        if (expires <= now.wall || expires - now.wall > 31 * DAY_MS || item.pausedAt != null ||
            scope.zone != item.choice.zone || !item.choice.includes(scope.measure) || grants.size >= 128) return null
        val grant = UUID.randomUUID().toString()
        val access = SiteAccess(user, scope, expires, now.elapsed + (expires - now.wall), now.boot, share)
        grants[grant] = access
        removals[grant] = access
        return grant
    }

    fun read(user: SiteOwner, scope: SiteScope, grant: String, share: Boolean = false): JSONObject {
        if (!available()) return blocked("unavailable")
        val now = sample()
        val access = grants[grant]
        if (access == null || user != owner || access.owner != user || access.scope != scope ||
            access.share != share || !access.live(now)) return blocked("denied")
        if (share) grants.remove(grant)
        val result = source(scope.alias)?.read(scope, now) ?: return blocked("unavailable")
        return if (user == owner && available()) result else blocked("denied")
    }

    /** Only the current session of the approving account, with the exact scope, before the grant expires.
     * A replaced session of the same account may erase but cannot read. */
    fun remove(user: SiteOwner, scope: SiteScope, grant: String, erase: Boolean): Boolean {
        if (owner != user || grant !in removals) return false
        val now = sample()
        val access = removals[grant] ?: return false
        if (access.owner.owner != user.owner || access.scope != scope || !access.live(now)) return false
        grants.remove(grant)
        removals.remove(grant)
        return !erase || revoke(scope.alias)
    }

    private fun sample(): SiteClock {
        val now = clock()
        val previous = last
        val origin = anchor
        if (previous != null && origin != null && (now.boot != previous.boot || now.elapsed < previous.elapsed ||
            abs((now.wall - origin.wall) - (now.elapsed - origin.elapsed)) > 1000)) {
            fence()
            sources.values.forEach { it.gap(minOf(now.wall, previous.wall), maxOf(now.wall, previous.wall), now) }
            anchor = now
            save()
        }
        if (origin == null) anchor = now
        last = now
        grants.values.removeAll { !it.live(now) }
        removals.values.removeAll { !it.live(now) }
        var pruned = false
        sources.values.forEach { if (it.prune(now)) pruned = true }
        if (pruned) save()
        return now
    }

    private fun save() {
        val identity = owner ?: return
        val trusted = windows.values.filter { it.visible }.minOfOrNull { it.last }?.let { at ->
            checkNotNull(anchor).let { it.wall + (at - it.elapsed) }
        }
        vault.save(identity.owner, sources.values, trusted)
    }
}
