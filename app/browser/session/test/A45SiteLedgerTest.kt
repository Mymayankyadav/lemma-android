package io.github.mymayankyadav.lemma.browser.activity.ledger

import io.github.mymayankyadav.lemma.browser.activity.B55SiteAdapter
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import javax.crypto.KeyGenerator
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.lemma.browser.shell.activity.*
import org.lemma.browser.shell.history.HistoryPrivacy

internal class A45SiteLedgerTest {
    private val root = Files.createTempDirectory("a45")
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val vault = SiteVault(root) { key }
    private val utc = ZoneId.of("UTC")
    private val date = LocalDate.of(2026, 3, 8)
    private val site = Selection(7, "sample.invalid", utc, false, true, true)
    private val owner = SiteOwner("alice", "session-a")
    private val eligible = WindowState(true, true, true, true, true)
    private var now = SiteClock(date.midnight(utc), 0, 1)
    private var enabled = true
    private var installed = true
    private fun fresh() = SiteLedger(vault, { now }, { enabled }, { installed }).apply { session(owner) }
    private var ledger = fresh()
    private fun start(selection: Selection = site): WindowGrant {
        check(ledger.consent(selection))
        return checkNotNull(ledger.open(eligible))
    }
    private fun window() = checkNotNull(ledger.open(eligible))
    private fun advance(ms: Long) { now = now.copy(wall = now.wall + ms, elapsed = now.elapsed + ms) }
    private fun add(window: WindowGrant, signal: LocalSignal) = check(ledger.observe(window, eligible, signal))
    private fun total() = ledger.status().single().today
    private fun scope(measure: Measure = Measure.VISITS, day: LocalDate = date, zone: ZoneId = utc) =
        SiteScope(measure, "site_7", day, day.plusDays(1), zone, "day", "goal", "goal", "a".repeat(64))
    private fun allow(scope: SiteScope = scope(), share: Boolean = false) =
        checkNotNull(ledger.approve(owner, scope, now.wall + 60_000, true, share))
    private fun read(scope: SiteScope = scope()) = ledger.read(owner, scope, allow(scope))
    private fun count(scope: SiteScope = scope()): Long = read(scope).strictLong("value")
    private fun hidden(result: JSONObject, reason: String) {
        check(result.length() == 1 && result.getString("coverage") == reason) { result.toString() }
    }
    @After fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun offAbsentDeniedAndExcludedStatesHaveNoSignals() {
        enabled = false
        check(!ledger.consent(site) && ledger.open(eligible) == null)
        enabled = true; installed = false
        check(!ledger.consent(site))
        installed = true
        check(ledger.consent(site))
        for (bad in listOf(eligible.copy(personal = false), eligible.copy(focused = false),
            eligible.copy(unlocked = false), eligible.copy(visible = false), eligible.copy(selected = false))) {
            check(ledger.open(bad) == null)
            val entry = window()
            check(!ledger.observe(entry, bad, LocalSignal.Visit(7, 0)))
            check(!ledger.heartbeat(entry, eligible))
        }
        check(count() == 0L)
    }

    @Test fun twoOverlappingWindowsProduceFourVisitsAndTwentyOneMinutes() {
        val first = start(); val second = window()
        for (i in 0 until 126) {
            val at = now.elapsed
            if (i == 0 || i == 85) add(first, LocalSignal.Visit(7, at))
            if (i == 42 || i == 89) add(second, LocalSignal.Visit(7, at))
            advance(10_000)
            if (i >= 42) add(second, LocalSignal.Active(7, at, now.elapsed))
            else check(ledger.heartbeat(second, eligible))
            if (i < 90) add(first, LocalSignal.Active(7, at, now.elapsed))
            else check(ledger.heartbeat(first, eligible))
        }
        check(count() == 4L && count(scope(Measure.ACTIVE)) == 1260L)
        check(total() == SiteSummary(4, 1260, false))
    }

    @Test fun delayedAndReplayedOverlapsOnlyAddUncoveredParts() {
        val first = start(); val second = window()
        add(first, LocalSignal.Visit(7, 0)); add(first, LocalSignal.Visit(7, 0)); add(second, LocalSignal.Visit(7, 0))
        advance(10_000)
        add(first, LocalSignal.Active(7, 3000, 6000))
        add(first, LocalSignal.Active(7, 8000, 10000))
        add(second, LocalSignal.Active(7, 1000, 9000))
        add(second, LocalSignal.Active(7, 1000, 9000))
        check(count() == 2L && count(scope(Measure.ACTIVE)) == 9L)
    }

    @Test fun civilMidnightSplitsMillisecondsBeforeRounding() {
        check(ledger.consent(site)); advance(DAY_MS - 2500)
        val window = window()
        advance(7000)
        add(window, LocalSignal.Active(7, now.elapsed - 7000, now.elapsed))
        check(count(scope(Measure.ACTIVE)) == 2L)
        check(count(scope(Measure.ACTIVE, date.plusDays(1))) == 4L)
        val rolling = scope(Measure.ACTIVE).copy(window = "rolling", end = date.plusDays(2))
        check(count(rolling) == 7L)
    }

    @Test fun daylightSavingDaysUseCivilBoundaries() {
        val zone = ZoneId.of("America/New_York")
        for ((start, hours) in listOf(date to 23L, LocalDate.of(2026, 11, 1) to 25L)) {
            ledger.erase()
            now = SiteClock(start.midnight(zone), 0, 5)
            check(ledger.consent(Selection(7, "sample.invalid", zone, false, true, true)))
            val duration = hours * 3_600_000
            check(start.plusDays(1).midnight(zone) - start.midnight(zone) == duration)
            advance(duration - 1000)
            val active = window(); advance(4000)
            add(active, LocalSignal.Active(7, duration - 1000, duration + 3000))
            check(count(scope(Measure.ACTIVE, start, zone)) == 1L)
            check(count(scope(Measure.ACTIVE, start.plusDays(1), zone)) == 3L)
            check(ledger.approve(owner, scope(Measure.VISITS, start, utc), now.wall + 60_000, true) == null)
        }
    }

    @Test fun pauseDeniesReadsAndMarksPreviouslyUncoveredTimeAsPartial() {
        val first = start(); add(first, LocalSignal.Visit(7, 0))
        val grant = allow(); check(ledger.pause("site_7", true))
        hidden(ledger.read(owner, scope(), grant), "denied")
        check(ledger.open(eligible) == null && !ledger.heartbeat(first, eligible))
        advance(2000); check(ledger.pause("site_7", false))
        hidden(read(), "partial")
        check(total() == SiteSummary(1, 0, true))
    }

    @Test fun crashStopsAtLastTrustedHeartbeatAndNoSessionOrGrantSurvives() {
        val first = start(); val previous = allow()
        advance(5000); add(first, LocalSignal.Active(7, 0, 5000))
        advance(300_000); ledger = fresh()
        check(total() == SiteSummary(0, 5, true))
        hidden(read(scope(Measure.ACTIVE)), "partial")
        hidden(ledger.read(owner, scope(), previous), "denied")
        check(!ledger.heartbeat(first, eligible))
    }

    @Test fun aCleanCloseDoesNotAddIdleTimeOrLoseCoverage() {
        val first = start(); advance(5000); add(first, LocalSignal.Active(7, 0, 5000))
        ledger.close(first); advance(120_000); ledger = fresh()
        check(count(scope(Measure.ACTIVE)) == 5L)
    }

    @Test fun blurClosesTheCheckpointAndResumeRejectsPreFocusSignals() {
        val first = start()
        advance(5000); add(first, LocalSignal.Active(7, 0, 5000))
        ledger.blur(first)
        check(!checkNotNull(vault.read()).has("open"))
        advance(90_000)
        check(!ledger.heartbeat(first, eligible))
        check(!ledger.resume(first, eligible.copy(focused = false), now.elapsed))
        check(ledger.resume(first, eligible, now.elapsed))
        check(!ledger.observe(first, eligible, LocalSignal.Visit(7, 94000)))
        advance(2000)
        add(first, LocalSignal.Active(7, 90000, 97000))
        check(count(scope(Measure.ACTIVE)) == 7L && count() == 0L)
    }

    @Test fun disabledSourceStaysPausedAfterCapabilityReturnsUntilOwnerResumes() {
        val first = start()
        val token = allow()
        enabled = false
        ledger.unavailable()
        enabled = true
        check(!ledger.heartbeat(first, eligible) && ledger.open(eligible) == null)
        hidden(ledger.read(owner, scope(), token), "denied")
        advance(1000)
        check(ledger.pause("site_7", false))
        hidden(read(), "partial")
    }

    @Test fun missedHeartbeatAndExplicitKitGapHaveNoInventedDuration() {
        val first = start(); advance(20_000)
        add(first, LocalSignal.Active(7, 0, 20_000))
        advance(3000); add(first, LocalSignal.Gap(7, 20_000, 23_000))
        check(total() == SiteSummary(0, 0, true))
        hidden(read(scope(Measure.ACTIVE)), "partial")
    }

    @Test fun rebootAndClockCorrectionsFenceOldGrantsAndConnections() {
        val first = start()
        val grant = allow()
        now = now.copy(wall = now.wall + 6000)
        check(!ledger.heartbeat(first, eligible))
        hidden(ledger.read(owner, scope(), grant), "denied")
        val second = window()
        now = now.copy(wall = now.wall - 3000, boot = 2)
        check(!ledger.heartbeat(second, eligible))
        hidden(read(), "partial")
    }

    @Test fun accountRotationAndSignOutEraseDiskAndStaleCallbacks() {
        val first = start(); add(first, LocalSignal.Visit(7, 0))
        val token = allow()
        ledger.session(SiteOwner("bob", "b"))
        check(vault.read() == null && ledger.status().isEmpty() && !ledger.heartbeat(first, eligible))
        hidden(ledger.read(owner, scope(), token), "denied")
        ledger.session(owner); start(); ledger.session(null)
        check(vault.read() == null && ledger.status().isEmpty() && ledger.identity() == null)
    }

    @Test fun sameOwnerNewSessionRequiresFreshReadPermission() {
        val first = start(); add(first, LocalSignal.Visit(7, 0)); ledger.close(first)
        val token = allow()
        ledger.session(owner.copy(session = "changed"))
        hidden(ledger.read(owner, scope(), token), "denied")
        check(total().visits == 1L)
    }

    @Test fun historyErasePurgesEvenPausedSelectionsAndStopsOldCallbacks() {
        val first = start()
        add(first, LocalSignal.Visit(7, 0))
        val token = allow()
        check(ledger.pause("site_7", true))
        B55SiteAdapter.install { ledger.erase(); true }.use {
            HistoryPrivacy.delete { check(vault.read() == null && ledger.status().isEmpty()) }
        }
        hidden(ledger.read(owner, scope(), token), "denied")
        check(!ledger.heartbeat(first, eligible))
    }

    @Test fun scopeBindsEveryFieldAndOnlyOneMeasure() {
        val json = JSONObject().put("measure_id", "site.visits").put("unit", "count").put("alias", "site_7")
            .put("start_on", "2026-03-08").put("end_on", "2026-03-09").put("zone", "UTC").put("window", "day")
            .put("purpose", "goal").put("placement", "goal").put("binding", "a".repeat(64))
        check(SiteScope.parse(json) == scope())
        for ((key, value) in mapOf("measure_id" to "device.app_seconds", "unit" to "seconds",
            "alias" to "sample.invalid", "start_on" to "2026-02-31", "end_on" to "2026-03-08",
            "zone" to "bad zone", "window" to "week", "purpose" to "anything", "placement" to "web",
            "binding" to "short", "extra" to "field")) {
            check(runCatching { SiteScope.parse(JSONObject(json.toString()).put(key, value)) }.isFailure)
        }
        start()
        val token = allow()
        val original = scope()
        for (changed in listOf(scope(Measure.ACTIVE), original.copy(alias = "site_8"),
            original.copy(purpose = "workflow"), original.copy(placement = "run"),
            original.copy(binding = "b".repeat(64)), original.copy(zone = ZoneId.of("Asia/Kolkata")),
            original.copy(window = "week", end = date.plusDays(7)), original.copy(window = "rolling"))) {
            hidden(ledger.read(owner, changed, token), "denied")
        }
    }

    @Test fun unapprovedExpiredOrDisabledReadIsNotZero() {
        start()
        check(ledger.approve(owner, scope(), now.wall + 100, false) == null)
        check(ledger.approve(owner, scope(), now.wall + DAY_MS * 31 + 1, true) == null)
        val token = allow()
        enabled = false; hidden(ledger.read(owner, scope(), token), "unavailable")
        enabled = true; advance(60_000)
        hidden(ledger.read(owner, scope(), token), "denied")
        hidden(read(scope(day = date.minusDays(1))), "partial")
        hidden(read(scope(day = date.plusDays(1))), "partial")
        check(count() == 0L)
    }

    @Test fun readRemovalKeepsTotalsAndSourceErasePurgesEvenIfFeatureIsOff() {
        val first = start(); add(first, LocalSignal.Visit(7, 0))
        val token = allow()
        check(ledger.remove(owner, scope(), token, false))
        hidden(ledger.read(owner, scope(), token), "denied")
        check(count() == 1L)
        val fresh = allow()
        enabled = false
        check(ledger.remove(owner, scope(), fresh, true))
        check(vault.read() == null && ledger.status().isEmpty())
        check(!ledger.heartbeat(first, eligible))
    }

    @Test fun independentShareConsentIsSingleUseAndContainsOnlyTheL75Projection() {
        val first = start()
        add(first, LocalSignal.Visit(7, 0))
        val read = allow()
        hidden(ledger.read(owner, scope(), read, true), "denied")
        val consent = allow(share = true)
        hidden(ledger.read(owner, scope(), consent), "denied")
        val out = ledger.read(owner, scope(), consent, true)
        check(out.keySet() == setOf("coverage", "unit", "value", "as_of", "version"))
        check(out.getString("unit") == "count" && out.strictLong("value") == 1L && out.strictLong("as_of") == now.wall)
        check(out.getString("version") == ledger.read(owner, scope(), read).getString("version"))
        check(listOf("sample.invalid", "site_7", "alice", "session-a", read, consent, "url", "title").none { it in out.toString() })
        hidden(ledger.read(owner, scope(), consent, true), "denied")
    }

    @Test fun durableFileContainsOnlyEncryptedSelectionAndDailyRows() {
        val first = start(); add(first, LocalSignal.Visit(7, 0))
        for (i in 0 until 40) {
            val from = now.elapsed; advance(5000); add(first, LocalSignal.Active(7, from, now.elapsed))
        }
        val saved = checkNotNull(vault.read())
        check(saved.keySet() == setOf("owner", "selection", "totals", "open"))
        val rows = saved.getJSONArray("totals")
        check(rows.length() == 1 && rows.getJSONObject(0).keySet() == setOf("alias", "day", "visits", "millis", "partial"))
        check("sample.invalid" !in rows.toString() && "alice" !in saved.toString())
        check(Files.list(root).use { it.count() } == 1L)
        val path = root.resolve("site-totals-v1")
        val bytes = Files.readAllBytes(path)
        check("sample.invalid" !in bytes.toString(Charsets.ISO_8859_1))
        bytes[bytes.lastIndex] = (bytes.last() + 1).toByte()
        Files.write(path, bytes)
        check(runCatching { fresh() }.isFailure)
    }

    @Test fun differentSitesAndMeasuresNeverMerge() {
        start(Selection(7, "site.invalid", utc, false, true, false))
        val current = start(Selection(8, "second.invalid", utc, false, false, true))
        add(current, LocalSignal.Visit(7, 0)); add(current, LocalSignal.Visit(8, 0))
        advance(3000)
        add(current, LocalSignal.Active(7, 0, 3000)); add(current, LocalSignal.Active(8, 0, 3000))
        check(ledger.approve(owner, scope(Measure.ACTIVE), now.wall + 60_000, true) == null)
        check(ledger.approve(owner, scope().copy(alias = "site_8"), now.wall + 60_000, true) == null)
        check(count() == 1L && count(scope(Measure.ACTIVE).copy(alias = "site_8")) == 3L)
        check(ledger.revoke("site_7"))
        check(ledger.status().single().alias == "site_8" && count(scope(Measure.ACTIVE).copy(alias = "site_8")) == 3L)
    }

    @Test fun retentionDropsClosedBucketsAndRejectsFabricatedAccount() {
        val active = start(); add(active, LocalSignal.Visit(7, 0))
        ledger.close(active)
        advance(32 * DAY_MS)
        hidden(read(), "partial")
        check(vault.read()!!.getJSONArray("totals").length() == 0)
        val current = scope(day = date.plusDays(32))
        val token = allow(current)
        hidden(ledger.read(SiteOwner("bob", owner.session), current, token), "denied")
        check(ledger.approve(owner, current.copy(alias = "site_8"), now.wall + 2000, true) == null)
        val next = window()
        ledger.close(next)
        check(vault.read()!!.getJSONArray("totals").length() == 0)
    }

    @Test fun realB55EntryReloadFragmentInSiteAndReturnNeverLeakLocations() {
        val first = start()
        var active = true
        lateinit var tracker: SiteActivityTracker
        val mount = checkNotNull(B55SiteAdapter.bind(first.revision, ledger.choices(), { active },
            { add(first, it) }) { grant, host ->
            checkNotNull(SiteActivityTracker.attach(SiteTabSource.MANUAL_PERSONAL, grant, host) { now.elapsed })
                .also { tracker = it }
        })
        tracker.focus("tab", true, true, true)
        fun enter(url: String, type: SiteNavigation = SiteNavigation.USER) {
            tracker.request("tab", type)
            tracker.pageStart("tab", url)
            tracker.location("tab", url)
            tracker.pageStop("tab", true)
        }
        val location = "https://sample.invalid/private?q=canary"
        enter(location)
        enter(location, SiteNavigation.RELOAD)
        tracker.location("tab", location + "#section")
        enter("https://sample.invalid/next")
        enter("https://other.invalid")
        advance(100)
        enter(location)
        check(count() == 2L)
        advance(5000); tracker.heartbeat()
        check(count(scope(Measure.ACTIVE)) == 5L)
        active = false
        advance(5000); tracker.heartbeat(); mount.close()
        check(tracker.retired && count(scope(Measure.ACTIVE)) == 5L)
        check(listOf("private", "canary", "other.invalid", "section", "next").none { it in vault.read().toString() })
    }

    @Test fun excludedKitSourcesNeverInvokeTheSignalReceiver() {
        val first = start()
        for (source in SiteTabSource.entries.filter { it != SiteTabSource.MANUAL_PERSONAL }) {
            val handle = B55SiteAdapter.bind(first.revision, ledger.choices(), { true }, { error("unexpected callback") }) {
                grant, host -> SiteActivityTracker.attach(source, grant, host) { error("clock not allowed") }
            }
            check(handle == null)
        }
        check(count() == 0L)
    }

    @Test fun theSameAccountAnnouncedAgainEndsLeasesAndMarksUnobservedTime() {
        val first = start(); add(first, LocalSignal.Visit(7, 0))
        val grant = allow()
        advance(5000); check(ledger.heartbeat(first, eligible))
        val issued = ledger.revision
        ledger.session(owner)
        check(ledger.revision > issued)
        check(!ledger.heartbeat(first, eligible) && !checkNotNull(vault.read()).has("open"))
        check(ledger.read(owner, scope(), grant).strictLong("value") == 1L)
        // A window in the background was not observing, so its silence marks nothing.
        val background = window(); ledger.blur(background)
        advance(60_000); ledger.session(owner)
        check(!ledger.resume(background, eligible, now.elapsed))
        check(count() == 1L && total() == SiteSummary(1, 0, false))
        val second = window()
        advance(5000); check(ledger.heartbeat(second, eligible))
        advance(60_000); ledger.session(owner)
        check(!ledger.heartbeat(second, eligible))
        hidden(read(), "partial")
        check(total() == SiteSummary(1, 0, true))
    }

    @Test fun unobservedTimeAcrossMidnightMarksBothDays() {
        check(ledger.consent(site)); advance(DAY_MS - 15_000)
        val late = window()
        advance(5000); check(ledger.heartbeat(late, eligible))
        advance(70_000); ledger.session(owner)
        hidden(read(), "partial")
        hidden(read(scope(day = date.plusDays(1))), "partial")
        advance(DAY_MS)
        check(count(scope(day = date.plusDays(2))) == 0L)
    }

    @Test fun aReadingsVersionNamesOnlyItsOwnPeriodAndMeasure() {
        check(ledger.consent(Selection(8, "other.invalid", utc, false, true, true)))
        val first = start(); add(first, LocalSignal.Visit(7, 0)); add(first, LocalSignal.Visit(8, 0)); ledger.close(first)
        advance(DAY_MS)
        val past = allow()
        val before = ledger.read(owner, scope(), past)
        val other = read(scope().copy(alias = "site_8"))
        check(other.strictLong("value") == 1L && other.getString("version") != before.getString("version"))
        val second = window(); add(second, LocalSignal.Visit(7, now.elapsed))
        val from = now.elapsed; advance(1000); add(second, LocalSignal.Active(7, from, now.elapsed))
        val after = ledger.read(owner, scope(), past)
        check(after.strictLong("value") == 1L && after.getString("version") == before.getString("version"))
        val today = scope(day = date.plusDays(1))
        val current = allow(today)
        val one = ledger.read(owner, today, current)
        check(one.strictLong("value") == 1L && one.getString("version") != before.getString("version"))
        val active = read(scope(Measure.ACTIVE, date.plusDays(1)))
        check(active.strictLong("value") == 1L && active.getString("version") != one.getString("version"))
        val more = now.elapsed; advance(3000); add(second, LocalSignal.Active(7, more, now.elapsed))
        check(count(scope(Measure.ACTIVE, date.plusDays(1))) == 4L)
        check(ledger.read(owner, today, current).getString("version") == one.getString("version"))
        advance(1000); add(second, LocalSignal.Visit(7, now.elapsed))
        val two = ledger.read(owner, today, current)
        check(two.strictLong("value") == 2L && two.getString("version") != one.getString("version"))
        check(ledger.read(owner, today, current).getString("version") == two.getString("version"))
        check(Regex("[0-9a-f]{32}").matches(two.getString("version")))
        ledger.close(second); ledger = fresh()
        check(read(today).getString("version") == two.getString("version"))
    }

    @Test fun unreadableTotalsAreRemovedAndNeverAdopted() {
        val first = start(); add(first, LocalSignal.Visit(7, 0)); ledger.close(first)
        val path = root.resolve("site-totals-v1")
        val bytes = Files.readAllBytes(path)
        bytes[bytes.lastIndex] = (bytes.last() + 1).toByte()
        Files.write(path, bytes)
        val next = SiteLedger(vault, { now }, { enabled }, { installed })
        check(runCatching { next.session(owner) }.isFailure)
        check(next.identity() == null && !vault.hasLocalData())
        next.session(owner)
        check(next.identity() == owner && next.status().isEmpty())
    }

    @Test fun aKeyFaultKeepsTheTotalsForTheNextAttempt() {
        val first = start(); add(first, LocalSignal.Visit(7, 0)); ledger.close(first)
        var fault = true
        val guarded = SiteVault(root) { if (fault) throw java.security.KeyStoreException("unavailable") else key }
        val next = SiteLedger(guarded, { now }, { enabled }, { installed })
        check(runCatching { next.session(owner) }.isFailure)
        check(next.identity() == null && next.status().isEmpty() && Files.size(root.resolve("site-totals-v1")) > 0L)
        fault = false
        next.session(owner)
        check(next.identity() == owner && next.status().single().today == SiteSummary(1, 0, false))
    }

    @Test fun eraseEmptiesTheFileAndAnEmptyLeftoverIsNoData() {
        val first = start(); add(first, LocalSignal.Visit(7, 0))
        // A second name for the same file shows what the erase leaves on disk behind the removed name.
        val aside = Files.createTempDirectory("a45-aside")
        try {
            val kept = Files.createLink(aside.resolve("kept"), root.resolve("site-totals-v1"))
            check(Files.size(kept) > 0L)
            ledger.erase()
            check(Files.size(kept) == 0L)
        } finally { aside.toFile().deleteRecursively() }
        check(!vault.hasLocalData() && Files.list(root).use { it.count() } == 0L)
        Files.write(root.resolve("site-totals-v1"), ByteArray(0))
        check(vault.read() == null && !vault.hasLocalData())
        check(fresh().status().isEmpty())
    }

    private fun restart(day: LocalDate) {
        now = SiteClock(day.midnight(utc) + 3_600_000, 0, now.boot + 1)
        ledger = fresh()
    }

    @Test fun aClockSetBackKeepsLaterDaysAndNeverReadsThemAsZero() {
        val first = start(); add(first, LocalSignal.Visit(7, 0)); ledger.close(first)
        advance(DAY_MS)
        val second = window(); add(second, LocalSignal.Visit(7, now.elapsed))
        advance(1000); add(second, LocalSignal.Visit(7, now.elapsed))
        ledger.close(second)
        // The app starts with the wrong date, counts there, stops, and starts again with the right one.
        restart(date.minusDays(3))
        val wrong = window(); add(wrong, LocalSignal.Visit(7, 0)); ledger.close(wrong)
        hidden(read(scope(day = date.minusDays(3))), "partial")
        restart(date.plusDays(3))
        check(count() == 1L)
        val rows = checkNotNull(vault.read()).getJSONArray("totals")
        val kept = (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getString("day") }
        check(kept.getValue(date.plusDays(1).toString()).getLong("visits") == 2L)
        // The clock went back on the second day. Nothing says what happened from then until the restart.
        for (day in 1L..3L) hidden(read(scope(day = date.plusDays(day))), "partial")
        hidden(read(scope().copy(window = "rolling", end = date.plusDays(3))), "partial")
        advance(DAY_MS)
        check(count(scope(day = date.plusDays(4))) == 0L)
    }

    @Test fun aDayThatTheWrongClockReachesAgainIsNotComplete() {
        check(ledger.consent(site))
        for (day in 0 until 5) {
            val open = window(); add(open, LocalSignal.Visit(7, now.elapsed)); ledger.close(open)
            advance(DAY_MS)
        }
        ledger.close(window())
        restart(date.plusDays(2)); advance(DAY_MS)
        val again = window(); add(again, LocalSignal.Visit(7, now.elapsed)); ledger.close(again)
        restart(date.plusDays(6))
        check(count() == 1L && count(scope(day = date.plusDays(1))) == 1L && count(scope(day = date.plusDays(4))) == 1L)
        for (day in listOf(2L, 3L, 5L, 6L)) hidden(read(scope(day = date.plusDays(day))), "partial")
    }

    @Test fun aSecondClockChangeKeepsEveryDayItReachesAgainIncomplete() {
        check(ledger.consent(site))
        fun day() { val open = window(); add(open, LocalSignal.Visit(7, now.elapsed)); ledger.close(open); advance(DAY_MS) }
        repeat(9) { day() }
        ledger.close(window())
        restart(date.plusDays(4)); ledger.close(window())
        restart(date.plusDays(3)); repeat(3) { day() }
        ledger.close(window())
        restart(date.plusDays(14))
        for (day in listOf(0L, 1L, 2L, 7L, 8L)) check(count(scope(day = date.plusDays(day))) == 1L)
        for (day in (3L..6L) + (9L..14L)) hidden(read(scope(day = date.plusDays(day))), "partial")
    }

    @Test fun aClockSetForwardAndBackLeavesNoCompleteZeroAndCountingGoesOn() {
        val first = start(); add(first, LocalSignal.Visit(7, 0)); ledger.close(first)
        advance(DAY_MS); ledger.close(window())
        // Two months ahead the closed days expire. They cannot come back as days without a visit.
        restart(date.plusDays(60))
        restart(date.plusDays(1))
        for (day in 0L..1L) hidden(read(scope(day = date.plusDays(day))), "partial")
        advance(DAY_MS)
        val next = window(); add(next, LocalSignal.Visit(7, now.elapsed)); ledger.close(next)
        check(count(scope(day = date.plusDays(2))) == 1L)
        restart(date.plusDays(3))
        check(count(scope(day = date.plusDays(2))) == 1L && count(scope(day = date.plusDays(3))) == 0L)
    }

    @Test fun aRunningAppKeepsLaterDaysWhenItsClockIsCorrected() {
        val first = start(); add(first, LocalSignal.Visit(7, 0)); ledger.close(first)
        now = now.copy(wall = now.wall - 2 * DAY_MS)
        check(total() == SiteSummary(0, 0, true))
        now = now.copy(wall = now.wall + 2 * DAY_MS)
        check(total() == SiteSummary(1, 0, true))
        hidden(read(), "partial")
    }

    @Test fun repeatedClockChangesKeepTheLedgerBounded() {
        check(ledger.consent(site))
        for (round in 0 until 6) {
            // Each round uses 40 days of its own, always before the round it follows.
            restart(date.plusYears(6L - round))
            for (day in 0 until 40) {
                val open = window(); add(open, LocalSignal.Visit(7, now.elapsed)); ledger.close(open)
                advance(DAY_MS)
            }
            check(checkNotNull(vault.read()).getJSONArray("totals").length() <= 2 * (RETAIN_CLOSED_DAYS.toInt() + 1))
        }
        hidden(read(scope(day = date.plusYears(6))), "partial")
        advance(40 * DAY_MS); ledger.status()
        val rows = checkNotNull(vault.read()).getJSONArray("totals")
        check((0 until rows.length()).none { rows.getJSONObject(it).getString("day") < now.date(utc).minusDays(31).toString() })
    }

    @Test fun totalsSavedBeforeTheLastDayWasRecordedStillLoad() {
        val first = start(); add(first, LocalSignal.Visit(7, 0)); ledger.close(first)
        val saved = checkNotNull(vault.read())
        saved.getJSONArray("selection").getJSONObject(0).remove("seen")
        val restored = vault.restore(saved, now).getValue(7)
        check(restored.seen == date && restored.interrupted == null && restored.days.getValue(date).visits == 1L)
    }

    @Test fun denyAddressesCredentialsAndInvalidHostnamesAtSelection() {
        for (input in listOf("https://sample.invalid", "a:123", "owner@host", "host/secret", "host?key", "host#x",
            "*.invalid", "x..com", "new-tab.lemma.invalid", "256.0.1.1")) {
            check(runCatching { Selection(1, input, utc, false, true, true) }.isFailure)
        }
        check(Selection(1, "SAMPLE.invalid.", utc, false, true, true).hostname == "sample.invalid")
    }
}
