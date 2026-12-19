package io.github.mymayankyadav.lemma.browser.mini

import android.app.AlertDialog
import android.app.Dialog
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.graphics.Rect
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.PopupWindow
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.BrowserIdle
import io.github.mymayankyadav.lemma.browser.A26MediaLoopback
import io.github.mymayankyadav.lemma.browser.BrowserSearch
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBindingInstrumentation
import io.github.mymayankyadav.lemma.gateway.CommandGateway
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.guard.AuditDestination
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.GuardedDriveActivity
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.SharedPersonalTabs
import org.lemma.browser.shell.tabs.TabDatabase
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Device checks against the live Gecko Personal registry and B39 runtime. */
object MiniKitInstrumentation {
    @JvmStatic fun run(instrumentation: Instrumentation) {
        try {
            Class.forName("org.lemma.browser.shell.mini.MiniBrowserView")
        } catch (_: ClassNotFoundException) {
            return // The Control-approved main Kit pin predates B39.
        }
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MiniBrowserHostInstrumentation.FixtureActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MiniBrowserHostInstrumentation.FixtureActivity
        var draws: BrowserIdle.DrawSample? = null
        try {
            val adapter = await(instrumentation, "The A24 adapter did not install") {
                MiniBrowserLayer.find(activity)?.let { declared(it, "kit") as MiniBrowserKit }
            }
            val controller = ui(instrumentation) { checkNotNull(B39.call(adapter.view(), "getController")) }
            val sample = ui(instrumentation) {
                BrowserIdle.DrawSample(activity, B39.call(adapter.view(), "getGeckoView") as GeckoView, "MiniKit")
            }
            draws = sample
            MiniAdapterContractInstrumentation.run(instrumentation, activity, adapter, controller)
            // Exercise Watch before starting the guarded process. Keep both owner flows
            // ahead of the six-tab eviction test and the shared omnibox's IME transition.
            MiniWatchCompanionInstrumentation.run(instrumentation, activity, adapter, controller)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ui(instrumentation) { sample.mark("before Drive") }
                letClaudeDriveHandsOff(instrumentation, activity, adapter, controller)
                ui(instrumentation) { sample.mark("after Drive") }
            }
            personalTransferAndPrivateAdmission(instrumentation, activity, adapter, controller)
            searchAndBackgroundTabShareTheMiniRegistry(instrumentation, activity, adapter)
            closingFullGuardSetupReleasesRegistry(instrumentation, activity, adapter)
            opensSharedOmniboxWhenPackaged(instrumentation, activity, adapter, controller)
        } finally {
            try {
                ui(instrumentation, activity::finish)
                BrowserIdle.await(instrumentation, "MiniKit fixture cleanup")
            } finally {
                ui(instrumentation) { draws?.close() }
            }
        }
    }

    private fun personalTransferAndPrivateAdmission(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any) = ui(instrumentation) {
        val registry = PersonalBrowserSession.registry(activity)
        val ids = (1..6).map { index -> checkNotNull(adapter.open("https://example.invalid/a24/$index", Mode.FLOAT)) }
        check(B39.call(controller, "hasWindowBadge", ids.first()) == false) { "The oldest member kept its mini badge" }
        check(B39.call(controller, "hasWindowBadge", ids.last()) == true) { "The newest member has no mini badge" }
        check(registry.knownPage(ids.first())?.fullView?.session?.isOpen == true) { "Eviction lost an ordinary tab" }
        val gecko = B39.call(adapter.view(), "getGeckoView") as GeckoView
        val selected = checkNotNull(registry.knownPage(ids.last()))
        val original = checkNotNull(gecko.session)
        val moved = checkNotNull(B39.call(controller, "show", B39.mode(Mode.FULL)))
        check(B39.call(moved, "getId") == selected.id && selected.fullView.session === original && gecko.session == null)
        ManualTabView.sharedPersonal(activity, "about:blank", registry, {}, emptyList()) { false }.use { full ->
            check(full.selectSharedTab(ids.first())) { "The ordinary full switcher lost the evicted tab" }
            check(full.selectSharedTab(selected.id)) { "The full shell could not show the transferred tab" }
            check(selected.fullView.session === original) { "The full shell reconstructed the Personal session" }
            reattachingSensitiveTabKeepsItsTitleOutOfRoom(activity, full, selected)
            full.prepareMiniTransfer(selected.id)
        }
        check(adapter.restore(selected.id) && gecko.session === original) { "Returning to mini changed the Personal session" }
        listOf("private" to true, "lemma-drive-fixture" to true, "ai:fixture" to true, "unknown" to false).forEach { profile ->
            val forbidden = GeckoSession(GeckoSessionSettings.Builder().contextId(profile.first).usePrivateMode(profile.second).build())
            val owner = GeckoView(activity).apply { setSession(forbidden) }
            val rejected = B39.call(adapter.view(), "openTab", B39.tab("forbidden-${profile.first}", owner), B39.mode(Mode.FLOAT))
            check(!B39.miniOpened(rejected) && owner.session === forbidden && gecko.session === original) {
                "A non-Personal session changed one of the views: ${profile.first}"
            }
            owner.releaseSession()
        }
    }

    /** Observe transient Room writes as well as the final row when the same Gecko tab changes owners. */
    private fun reattachingSensitiveTabKeepsItsTitleOutOfRoom(
        activity: MiniBrowserHostInstrumentation.FixtureActivity, full: ManualTabView, page: SharedPersonalTabs.Page,
    ) {
        val original = checkNotNull(page.address)
        val originalTitle = page.title
        val safe = "https://example.invalid/a25-title-replay"
        val marker = "A25 synthetic replay title"
        val file = activity.noBackupFilesDir.resolve(TabDatabase.FILE_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TABLE a25_title_probe (seen INTEGER NOT NULL)")
            try {
                db.execSQL("CREATE TRIGGER a25_title_write AFTER INSERT ON tab_details " +
                    "WHEN NEW.title = 'A25 synthetic replay title' BEGIN INSERT INTO a25_title_probe VALUES (1); END")
                fun writes() = db.rawQuery("SELECT COUNT(*) FROM a25_title_probe", null).use {
                    check(it.moveToFirst())
                    it.getInt(0)
                }
                page.onLocation(safe)
                page.onTitle(marker)
                check(writes() > 0) { "The probe did not observe the safe Personal title write" }
                db.execSQL("DELETE FROM a25_title_probe")
                page.onTitle("Public fixture title")
                full.prepareMiniTransfer(page.id)
                page.onLocation("$safe?private=1#fragment")
                page.onTitle(marker)
                check(full.selectSharedTab(page.id))
                check(writes() == 0) { "Reattaching persisted a query-bearing tab's title" }
                db.rawQuery("SELECT t.address, d.title FROM open_tabs t JOIN tab_details d ON d.id=t.id WHERE t.id=?",
                    arrayOf(page.id)).use {
                    check(it.moveToFirst() && it.isNull(0) && it.getString(1).isEmpty()) {
                        "Room retained a sensitive URL or associated title"
                    }
                }
            } finally {
                db.execSQL("DROP TRIGGER IF EXISTS a25_title_write")
                db.execSQL("DROP TABLE a25_title_probe")
                page.onLocation(original)
                page.onTitle(originalTitle)
            }
        }
    }

    private fun searchAndBackgroundTabShareTheMiniRegistry(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit) {
        val source = "https://example.invalid/a24-shared-source"
        val background = "https://example.invalid/a24-shared-background?keep=1#anchor"
        val original = ui(instrumentation) {
            checkNotNull(adapter.open(source, Mode.FLOAT))
            checkNotNull((B39.call(adapter.view(), "getGeckoView") as GeckoView).session)
        }
        val opened = CompletableFuture<JSONObject>()
        ui(instrumentation) { BrowserSearch.openTab(activity, background, true, { true }, opened::complete) }
        check(opened.get(5, TimeUnit.SECONDS).getBoolean("ok"))
        val found = CompletableFuture<JSONObject>()
        ui(instrumentation) { BrowserSearch.searchLocal(activity, "a24-shared-", 10, { true }, found::complete) }
        val rows = found.get(5, TimeUnit.SECONDS).getJSONArray("results")
        val tabs = (0 until rows.length()).map { rows.getJSONObject(it) }
            .filter { it.optString("kind") == "tab" }.map { it.getString("url") }
        check(source in tabs && background in tabs) { "A23 search did not see both tabs in the shared Personal list" }
        ui(instrumentation) {
            check((B39.call(adapter.view(), "getGeckoView") as GeckoView).session === original) {
                "A23 background open changed the selected mini session"
            }
        }
    }

    private fun closingFullGuardSetupReleasesRegistry(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit) {
        val registry = ui(instrumentation) { PersonalBrowserSession.registry(activity) }
        val capture = ui(instrumentation) {
            PersonalBrowserSession.beforeFullGuard()
            val full = ManualTabView.sharedPersonal(activity, "about:blank", registry, {}, emptyList()) { false }
            full.suspendForSession().also { full.close() }
        }
        try {
            capture.get(5, TimeUnit.SECONDS)
            error("The canceled full Activity kept its checkpoint")
        } catch (_: ExecutionException) {
            ui(instrumentation) {
                check(registry.canDisplay) { "A destroyed full Activity left the Personal registry suspended" }
                adapter.takeReturnedTab()
            }
        }
    }

    private fun opensSharedOmniboxWhenPackaged(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any) {
        try {
            Class.forName("org.lemma.browser.shell.omnibox.OmniboxOverlay")
        } catch (_: ClassNotFoundException) {
            return // The exact B39 PR head predates the separate B28 implementation head.
        }
        val overlayId = activity.resources.getIdentifier("omnibox_overlay", "id", activity.packageName)
        val inputId = activity.resources.getIdentifier("browser_address", "id", activity.packageName)
        val card = ui(instrumentation) {
            check(adapter.show(Mode.FLOAT, null))
            CardReadiness(activity, adapter.view())
        }
        val document = await(instrumentation, "The mini page did not become visible before opening the shared omnibox",
            { card.detail }) {
            val state = checkNotNull(B39.call(controller, "getSnapshot"))
            val address = declared(adapter.view(), "address") as View
            val target = card.sample(address, B39.call(state, "getPageVisible") == true && adapter.watchPageVisible())
                ?: return@await null
            // Click in the same main-thread turn that checked the live, interactive card.
            check(address.performClick())
            target.document
        }
        var detail = ""
        await(instrumentation, "The B28 overlay did not open inside the mini card", { detail }) {
            val overlay = adapter.view().findViewById<View>(overlayId)
            val input = overlay?.findViewById<EditText>(inputId)
            detail = "present=${overlay != null} shown=${overlay?.isShown == true} measured=${(overlay?.width ?: 0) > 0} " +
                "editor=${input != null} sameDocument=${card.sameDocument(document)}"
            if (overlay == null || !overlay.isShown || overlay.width <= 0 || input == null) return@await null
            check(overlay.width <= adapter.view().width)
            true.takeIf { input.selectionStart == 0 && input.selectionEnd == input.length() }
        }
        ui(instrumentation) {
            check(adapter.show(Mode.BUBBLE, null))
            check(adapter.view().findViewById<View>(overlayId) == null) { "The shared omnibox survived mini minimisation" }
        }
    }

    private fun letClaudeDriveHandsOff(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any) {
        // Keep the default-port and query regression independent of the loopback's ephemeral port.
        check(MiniDriveAddress.forGuardedEntry("https://example.invalid:443/a24-drive?source=mini#reference") ==
            "https://example.invalid/a24-drive?source=mini")
        val video = instrumentation.context.assets.open("a26/lecture.mp4").use { it.readBytes() }
        A26MediaLoopback(video).use { fixture ->
            val wasSecure = ui(instrumentation) { activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
            ui(instrumentation) { activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            try {
                checkDriveTransfer(instrumentation, activity, adapter, controller, fixture)
            } finally {
                if (!wasSecure) ui(instrumentation) { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            }
        }
    }

    /** Load the local HTTPS fixture in a detached probe as in BrowserEntryInstrumentation.
     * Only adapter.open selects the Personal tab. Gecko reports its actual location and title. */
    private fun openDrivePage(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
        adapter: MiniBrowserKit, controller: Any, fixture: A26MediaLoopback, target: String): Pair<String, GeckoSession> {
        val probe = ui(instrumentation) { GeckoSession(GeckoSessionSettings.Builder().contextId("personal").build()) }
        val ready = AtomicBoolean()
        var restoration: AutoCloseable? = null
        try {
            ui(instrumentation) {
                probe.navigationDelegate = object : GeckoSession.NavigationDelegate {}
                probe.contentDelegate = object : GeckoSession.ContentDelegate {
                    override fun onTitleChange(session: GeckoSession, title: String?) {
                        if (session === probe && title == "A26 media ready") ready.set(true)
                    }
                }
                probe.open(InstalledDriveRuntime.personalRuntime(activity))
                probe.setActive(true)
                restoration = fixture.load(probe)
            }
            var opened: Pair<String, GeckoSession>? = null
            var state = "probeReady=false"
            return await(instrumentation, "The mini page was unavailable for Watch", { state }) {
                if (!ready.get()) return@await null
                val selected = opened ?: run {
                    val tab = checkNotNull(adapter.open(target, Mode.FLOAT))
                    tab to checkNotNull((B39.call(adapter.view(), "getGeckoView") as GeckoView).session)
                }.also { opened = it }
                val page = PersonalBrowserSession.registry(activity).knownPage(selected.first)
                val owner = B39.call(controller, "getSelectedTab")
                val sameSession = owner != null && B39.call(owner, "getId") == selected.first &&
                    B39.call(owner, "getSession") === selected.second &&
                    (B39.call(adapter.view(), "getGeckoView") as GeckoView).session === selected.second
                val exact = page?.address == target
                val loaded = page?.title == "A26 media ready"
                state = "probeReady=true sameSession=$sameSession exact=$exact loaded=$loaded"
                selected.takeIf { sameSession && exact && loaded && adapter.watchPageVisible() }
            }
        } finally {
            ui(instrumentation) {
                try { restoration?.close() } finally { if (probe.isOpen) probe.close() }
            }
        }
    }

    private fun checkDriveTransfer(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any,
        fixture: A26MediaLoopback) {
        val component = ComponentName(activity, GuardedDriveActivity::class.java)
        val declaration = activity.packageManager.getActivityInfo(component, 0)
        check(!declaration.exported && declaration.processName == "${activity.packageName}:lemma_drive")
        val handoff = ui(instrumentation) { declared(adapter, "drive") as MiniDriveHandoff }
        val authorizer = MiniDriveHandoff::class.java.getDeclaredField("authorizer").apply { isAccessible = true }
        val originalAuthorizer = ui(instrumentation) { authorizer.get(handoff) }
        val authorized = AtomicBoolean(true)
        val requests = AtomicInteger()
        val target = "${fixture.address}?source=mini#reference"
        val guardedPage = checkNotNull(MiniDriveAddress.forGuardedEntry(target))
        check(guardedPage == "${fixture.address}?source=mini")
        val (tab, originalSession) = openDrivePage(instrumentation, activity, adapter, controller, fixture, target)
        val siteAccess = ui(instrumentation) { SiteAccessBindingInstrumentation.Fixture(activity) }
        val watchGateway = SiteAccessWatchGateway(siteAccess)
        val watch = ui(instrumentation) {
            MiniWatchConnection(activity, { !activity.isFinishing }, adapter::watchPageVisible, { target },
                { error("The fixture controls the remote Watch grant and already has a real Site Access lease") },
                { false }, {}, {}, watchGateway)
        }
        val watchField = adapter.javaClass.getDeclaredField("watch").apply { isAccessible = true }
        val previousWatch = ui(instrumentation) { watchField.get(adapter) }
        try {
            ui(instrumentation) {
                siteAccess.account.attach()
                watchField.set(adapter, watch)
                check(watch.start(tab))
            }
            await(instrumentation, "The real Site Access account did not acquire the mini Watch window") {
                true.takeIf { siteAccess.account.window.get() === watchGateway.binding }
            }
            ui(instrumentation) {
                val defaults = RuleDefaults.bundled()
                val origin = checkNotNull(Origin.parse("https://${URI(guardedPage).rawAuthority}"))
                val rule = RuleRequest("fixture-owner", "fixture-phone", "fixture-task", defaults.revision, origin,
                    ActionClass.READ, Preset.READ_ONLY)
                val policy = DrivePolicy(RuleEngine(defaults), rule)
                // Only the remote authorization receipt is controlled. Every UI callback and the
                // production MiniDriveHandoff/GuardedDriveEntry launch below remain real.
                authorizer.set(handoff, MiniDriveHandoff.Authorizer { task ->
                    check(task == "Find the public fixture")
                    requests.incrementAndGet()
                    check(siteAccess.account.window.get() == null) {
                        "Watch kept the account Site Access window when the owner confirmed Drive"
                    }
                    val selected = checkNotNull(PersonalBrowserSession.registry(activity).knownPage(tab)?.address)
                    check(selected == target) { "Drive authorization changed the selected Personal page" }
                    check(selected.endsWith("#reference")) { "The Drive regression lost its selected page fragment" }
                    CompletableFuture.completedFuture(MiniDriveHandoff.Approved(selected, Instant.now().plusSeconds(60),
                        policy, AuditDestination("fixture-mini-drive", NetworkAudit {}), authorized::get,
                        { siteAccess.startWindow(); AutoCloseable { siteAccess.binding.end() } },
                        { authorized.set(false) }))
                })
            }
            val obscuredPrompt = withMenuMotion(instrumentation, adapter.view()) {
                openDrivePrompt(instrumentation, activity, adapter, controller, handoff, tab, guardedPage)
            }
            drivePromptYieldsToWorkspaceSheet(instrumentation, activity, handoff, obscuredPrompt)
            val dialog = withMenuMotion(instrumentation, adapter.view()) {
                openDrivePrompt(instrumentation, activity, adapter, controller, handoff, tab, guardedPage)
            }
            check(requests.get() == 0) { "Drive authorization happened before the native owner confirmation" }
            ui(instrumentation) {
                check(watchGateway.permitCurrent()) { "The Watch permit expired before Drive confirmation" }
                check(siteAccess.account.window.get() === watchGateway.binding) {
                    "An ordinary pause should retain Watch's resumable binding until Drive is confirmed"
                }
                check(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
                    "The native Drive prompt lost the workspace's screen protection"
                }
                val field = findDriveView(dialog.window!!.decorView) { it is EditText } as? EditText
                checkNotNull(field).setText("Find the public fixture")
            }
            // The tap posts the owner action after focus returns. The guarded Activity below
            // proves completion even while a visible Gecko texture is still producing frames.
            tapDrivePoint(instrumentation, ui(instrumentation) { drivePoint(dialog.getButton(AlertDialog.BUTTON_POSITIVE)) })
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val stack = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys activity activities"))
                    .bufferedReader().use { it.readText() }
                if (stack.lineSequence().any { "topResumedActivity" in it && "GuardedDriveActivity" in it }) {
                    check(requests.get() == 1)
                    ui(instrumentation) {
                        check(!dialog.isShowing && declared(handoff, "pendingAction") == null) {
                            "Drive started with a visible prompt or another action armed"
                        }
                        check(siteAccess.account.window.get() === siteAccess.binding) {
                            "Drive did not acquire the same account's real Site Access window"
                        }
                        val mini = (B39.call(adapter.view(), "getGeckoView") as GeckoView).session
                        val full = PersonalBrowserSession.registry(activity).knownPage(tab)?.fullView?.session
                        check(mini === originalSession || full === originalSession) { "Drive replaced the Personal session" }
                    }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    await(instrumentation, "The guarded Drive fixture did not return to the workspace") {
                        true.takeIf { activity.hasWindowFocus() }
                    }
                    return
                }
                SystemClock.sleep(100)
            }
            error("Let Claude drive did not open the dedicated guarded Activity")
        } finally {
            ui(instrumentation) {
                handoff.close()
                authorizer.set(handoff, originalAuthorizer)
                watch.close()
                watchField.set(adapter, previousWatch)
                siteAccess.close()
            }
        }
    }

    /** Supplies the remote receipt, then uses the production command lease and account window. */
    private class SiteAccessWatchGateway(
        private val siteAccess: SiteAccessBindingInstrumentation.Fixture,
    ) : MiniWatchConnection.WatchGateway {
        private val ends = Instant.now().plusSeconds(120)
        private val permit = CommandGateway.Permit(CommandGateway.Mode.WATCH, UUID.randomUUID(), null, null, 1, ends)
        val binding = siteAccess.windowBinding(permit.session(), canRequest = false)
        fun permitCurrent() = Instant.now().isBefore(ends)

        override fun hasStartPage() = true
        override fun start(setup: BrowserSessionHost.Setup) = CompletableFuture.completedFuture(
            BrowserSessionHost.Started(permit, BrowserSessionHost.Attach("fixture-attach-code", "fixture-attach-reference", ends)))
        override fun resume(paused: BrowserSessionHost.Started) = start(BrowserSessionHost.Setup(
            CommandGateway.Mode.WATCH, null, null, "Read the fixture", "research", false))
        override fun pendingRequest(id: UUID) =
            CompletableFuture.completedFuture<InstalledBrowserGateway.PendingRequest?>(null)
        override fun approveAttach(session: UUID, reference: String, request: UUID, client: UUID) =
            CompletableFuture.completedFuture<UUID>(null)
        override fun connect(permit: CommandGateway.Permit, kit: CommandGateway.Recipient): CommandGateway.Lease {
            val lease = siteAccess.openLease(permit, kit)
            try {
                binding.attach()
                return lease
            } catch (failure: RuntimeException) {
                lease.close()
                throw failure
            }
        }
        override fun pause(session: UUID, reason: BrowserSessionHost.Pause) {
            check(session == permit.session())
            if (reason == BrowserSessionHost.Pause.EXPIRED) binding.end() else binding.cancelPending()
        }
        override fun stop() = binding.end()
        override fun close() = binding.close()
    }

    /** One wait owns each record. The original timeout is always constructed first. */
    internal abstract class OptionsCounts(private val byteLimit: Int) {
        protected var overflow = 0
            private set

        protected fun increment(value: Int): Int {
            if (value < 65535) return value + 1
            overflow = 1
            return 65535
        }

        protected abstract fun suffix(): String

        fun timeout(original: String): String = try {
            val extra = suffix()
            if (extra.length <= byteLimit && extra.all { it in ' '..'~' }) original + extra else original
        } catch (_: Throwable) {
            // Only optional formatting and concatenation can fail inside this guard.
            original
        }
    }

    /** Short Floating Large Start anchor only. No target, geometry or clock retained. */
    internal class OptionsStart : OptionsCounts(104) {
        private var polls = 0
        private var ineligible = 0
        private var missingTarget = 0
        private var frameRejected = 0
        private var drawn = 0
        private var filtered = 0
        private var first = 0
        private var reacquired = 0
        private var changed = 0
        private var repeated = 0
        private var gap = 0
        private var backwards = 0
        private var outOfAge = 0
        private var valid = 0
        private var peak = 0
        private var lastReset = 0
        private var hadTarget = false

        fun frame(eligible: Boolean, candidate: Boolean, drawnTarget: Boolean) {
            polls = increment(polls)
            when {
                !eligible -> ineligible = increment(ineligible)
                !candidate -> missingTarget = increment(missingTarget)
                !drawnTarget -> frameRejected = increment(frameRejected)
                else -> drawn = increment(drawn)
            }
        }

        fun observe(drawnTarget: Boolean, missing: Boolean, reset: Boolean, delta: Long,
                    timely: Boolean, intervals: Int) {
            when {
                missing -> {
                    if (drawnTarget) filtered = increment(filtered)
                    if (hadTarget) lastReset = if (drawnTarget) 2 else 1
                }
                !hadTarget -> if (first == 0) first = 1 else reacquired = increment(reacquired)
                reset -> { changed = increment(changed); lastReset = 3 }
                delta == 0L -> repeated = increment(repeated)
                // Age was never sampled when the reply delta was outside 1..500.
                delta > 500L -> { gap = increment(gap); lastReset = 4 }
                delta < 0L -> { backwards = increment(backwards); lastReset = 5 }
                !timely -> { outOfAge = increment(outOfAge); lastReset = 6 }
                else -> valid = increment(valid)
            }
            hadTarget = !missing
            if (intervals > peak) peak = increment(peak)
        }

        override fun suffix() = " optStart1=$overflow,$polls,$ineligible,$missingTarget,$frameRejected,$drawn," +
            "$filtered,$first,$reacquired,$changed,$repeated,$gap,$backwards,$outOfAge,$valid,$peak,$lastReset"
    }

    /** Observe timely workspace replies with the same eligible target on both sides.
     * Never adopt a replacement document or send an extra check to the workspace. */
    internal class WorkspaceReply<T : Any>(activity: MiniBrowserHostInstrumentation.FixtureActivity,
                                           private val document: Long, private val intervals: Int = 1) {
        private val safety = declared(activity.layer, "safety") as WorkspaceBrowserSafety
        private var previous: T? = null
        private var lastReply = 0L

        private var steadyIntervals = 0

        fun observed(target: T?, counts: OptionsStart? = null): Boolean {
            val current = target?.takeIf { safety.documentEpoch() == document && safety.ready() }
            val reply = declared(safety, "lastReply") as Long
            val delta = reply - lastReply
            val timely = delta in 1L..500L && SystemClock.elapsedRealtime() - reply in 0L..250L
            val missing = current == null
            val reset = missing || current != previous
            if (reset) steadyIntervals = 0
            else if (reply != lastReply) steadyIntervals = if (timely) steadyIntervals + 1 else 0
            previous = current
            lastReply = reply
            counts?.observe(target != null, missing, reset, delta, timely, steadyIntervals)
            return timely && steadyIntervals >= intervals
        }
    }

    /** Read only during existing UI samples. A later recovery must not erase the first observed loss. */
    internal class WorkspaceHistory(private val activity: MiniBrowserHostInstrumentation.FixtureActivity,
                                    private val document: Long) {
        private val safety = declared(activity.layer, "safety") as WorkspaceBrowserSafety
        private val start = SystemClock.elapsedRealtime()
        private var previous = start
        private var maxGap = 0L
        private var maxAge: Long? = null
        private var firstDocumentLoss: String? = null
        private var firstReadyLoss: String? = null
        private var firstLeaseLoss: String? = null
        private var firstAttachmentLoss: String? = null
        private var firstServerPause: String? = null

        fun sample(stage: String, recipient: Boolean? = null, attached: Boolean? = null, serverPaused: Boolean? = null): String {
            val now = SystemClock.elapsedRealtime()
            val gap = now - previous
            previous = now
            val original = safety.documentEpoch() == document
            val ready = safety.ready()
            val reply = declared(safety, "lastReply") as Long
            val age = if (reply in 1L..now) now - reply else null
            maxGap = maxOf(maxGap, gap)
            if (original && age != null) maxAge = maxOf(maxAge ?: 0L, age)
            val mark = "$stage+${now - start}ms"
            if (firstReadyLoss == null && !ready) firstReadyLoss = mark
            if (firstLeaseLoss == null && recipient == false) firstLeaseLoss = mark
            if (firstAttachmentLoss == null && attached == false) firstAttachmentLoss = mark
            if (firstServerPause == null && serverPaused == true) firstServerPause = mark
            if (firstDocumentLoss == null && !original) {
                val address = declared(safety, "address")
                firstDocumentLoss = "$mark ready=$ready active=${declared(safety, "active")} " +
                    "addressMatches=${address != null && address == activity.web.url} loaded=${activity.web.progress == 100} " +
                    "resumed=${activity.resumed} ownerFocus=${activity.hasWindowFocus()} gapMs=$gap replyAgeMs=${age ?: "absent"}"
            }
            val watch = if (recipient == null) "" else " firstLeaseLoss=${firstLeaseLoss ?: "none"}" +
                " firstAttachmentLoss=${firstAttachmentLoss ?: "none"} firstServerPause=${firstServerPause ?: "none"}"
            return "maxGapMs=$maxGap maxOriginalAgeMs=${maxAge ?: "absent"} firstDocumentLoss=[${firstDocumentLoss ?: "none"}] " +
                "firstReadyLoss=${firstReadyLoss ?: "none"}$watch"
        }
    }

    internal data class CardTarget(val button: View, val hit: Rect, val window: Rect, val document: Long)

    /** Diagnostics only for the polling Drive menu and Watch Open waits. Record already sampled
     * values before CardReadiness mutates its history. Keep all formatting on the timeout path. */
    internal class CardAdvances {
        private var acquisitions = 0
        private var lastAcquisitionMs = -1L
        private var absent = 0
        private var ineligible = 0
        private var unready = 0
        private var changed = 0
        private var lastChangeMask = 0
        private var suppressedAdvances = 0
        private var noAdvance = 0
        private var valid = 0
        private var gapOnly = 0
        private var staleOnly = 0
        private var both = 0
        private var lastValidMs = -1L
        private var resetReason = 0
        private var resetMs = -1L
        private var resetIntervals = 0
        private var resetDelta = 0L
        private var resetAge = 0L

        fun observe(previous: CardTarget?, target: CardTarget?, eligible: Boolean, ready: Boolean,
                    sameTarget: Boolean, advanced: Boolean, intervals: Int, delta: Long, age: Long, elapsed: Long) {
            if (!sameTarget && advanced) suppressedAdvances++
            val reason = when {
                target == null -> {
                    absent++
                    if (!eligible) ineligible++ else if (!ready) unready++
                    if (previous == null) return // Repeated misses must not erase the last loss.
                    ABSENT
                }
                previous == null -> {
                    acquisitions++
                    lastAcquisitionMs = elapsed
                    return
                }
                !sameTarget -> {
                    changed++
                    // Button, hit rect, visible window, document. Never retain a View or coordinates.
                    lastChangeMask = (if (target.button !== previous.button) 1 else 0) or
                        (if (target.hit != previous.hit) 2 else 0) or
                        (if (target.window != previous.window) 4 else 0) or
                        (if (target.document != previous.document) 8 else 0)
                    CHANGED
                }
                !advanced -> {
                    noAdvance++
                    return
                }
                delta > 500L && age !in 0L..250L -> { both++; BOTH }
                delta > 500L -> { gapOnly++; GAP }
                age !in 0L..250L -> { staleOnly++; STALE }
                else -> {
                    valid++
                    lastValidMs = elapsed
                    return
                }
            }
            resetReason = reason
            resetMs = elapsed
            resetIntervals = intervals
            resetDelta = delta
            resetAge = age
        }

        fun summary(): String {
            val reason = when (resetReason) {
                ABSENT -> "absent"
                CHANGED -> "changed"
                GAP -> "gap"
                STALE -> "stale"
                BOTH -> "gap+stale"
                else -> "none"
            }
            return "neverAcquired=${acquisitions == 0} acquired=$acquisitions lastAcquisitionMs=$lastAcquisitionMs " +
                "absent=$absent ineligible=$ineligible unready=$unready changed=$changed lastChangeMask=$lastChangeMask " +
                "suppressedAdvances=$suppressedAdvances noAdvance=$noAdvance valid=$valid lastValidMs=$lastValidMs " +
                "gapOnly=$gapOnly staleOnly=$staleOnly both=$both lastReset=$reason resetMs=$resetMs " +
                "resetIntervals=$resetIntervals resetDeltaMs=$resetDelta resetAgeMs=$resetAge"
        }

        private companion object {
            const val ABSENT = 1
            const val CHANGED = 2
            const val GAP = 3
            const val STALE = 4
            const val BOTH = 5
        }
    }

    /** A visible card can be from the last draw before the workspace disconnected. Require the
     * same eligible button and document across a new reply from the real workspace observer. */
    internal class CardReadiness(private val activity: MiniBrowserHostInstrumentation.FixtureActivity, private val kit: View,
                                 private val watchAsk: Boolean = false) {
        private val safety = declared(activity.layer, "safety") as WorkspaceBrowserSafety
        private val start = SystemClock.elapsedRealtime()
        private var previous: CardTarget? = null
        private var lastReply = start
        private var steadyIntervals = 0
        private var drawnReply: Long? = null
        private var drawnAsk: CardTarget? = null
        private var askDocument: Long? = null
        private var lastSample = start
        private var maxGap = 0L
        private var maxAdvance = 0L
        private var draws = 0
        private var advances = 0
        private var stale = 0
        private var resets = 0
        private var peak = 0
        fun tapFresh() = SystemClock.elapsedRealtime() - lastReply in 0L..250L
        fun history() = "draws=$draws maxGapMs=$maxGap advances=$advances maxAdvanceMs=$maxAdvance " +
            "staleAdvances=$stale targetResets=$resets peakIntervals=$peak"
        var detail = ""
            private set

        fun sameDocument(document: Long) = safety.documentEpoch() == document
        fun workspaceReady() = safety.ready()

        fun sample(button: View, eligible: Boolean, forTap: Boolean = false, preDraw: Boolean = false,
                   diagnostics: CardAdvances? = null): CardTarget? {
            val reply = declared(safety, "lastReply") as Long
            val ready = safety.ready() && reply > start
            val observed = if (eligible && ready && activity.hasWindowFocus())
                cardTarget(activity, kit, button, safety.documentEpoch()) else null
            if (watchAsk && preDraw) {
                // A new channel at the same URL must never replace this Ask target.
                if (askDocument == null) askDocument = observed?.document
                drawnAsk = observed
            }
            val target = observed?.takeIf { !watchAsk || it == drawnAsk && it.document == askDocument }
            // A reply can be newer than the last one but already stale when the UI thread
            // handles the sample. Before injecting DOWN, observe two healthy intervals of
            // the existing 250 ms workspace check on the same target. Never re-open a menu.
            val now = SystemClock.elapsedRealtime()
            val age = now - reply
            val sameTarget = target != null && target == previous
            val advanced = reply > lastReply
            diagnostics?.observe(previous, target, eligible, ready, sameTarget, advanced, steadyIntervals,
                reply - lastReply, age, now - start)
            maxGap = maxOf(maxGap, now - lastSample)
            lastSample = now
            if (preDraw) draws++
            if (previous != null && !sameTarget) resets++
            if (advanced) {
                advances++
                maxAdvance = maxOf(maxAdvance, reply - lastReply)
                if (age !in 0L..250L) stale++
            }
            if (!sameTarget) steadyIntervals = 0
            else if (advanced) {
                // Ask needs two fresh replies for the same drawn target. The 250 ms
                // workspace poll is scheduled on the UI queue, not a frame clock.
                // Reject a gap beyond the live channel timeout even on a late callback.
                val limit = if (watchAsk) 2_000L else 500L
                steadyIntervals = if (reply - lastReply in 1L..limit && age in 0L..250L) steadyIntervals + 1 else 0
            }
            peak = maxOf(peak, steadyIntervals)
            val settled = sameTarget && advanced && (!forTap || steadyIntervals >= 2)
            // A passive pre-draw can witness the second real interval before the poll.
            // Only the poll can release input, after rechecking the whole target, the
            // exact same reply and its age. A repeated read earns no interval.
            if (!sameTarget || advanced) drawnReply = if (preDraw && forTap && settled) reply else null
            val confirmed = !preDraw && forTap && sameTarget && steadyIntervals >= 2 &&
                drawnReply == reply && age in 0L..250L
            if (!preDraw) drawnReply = null
            previous = target
            lastReply = reply
            detail = "ownerFocus=${activity.hasWindowFocus()} shown=${button.isShown} ready=$ready " +
                "hit=${target != null} ageMs=$age intervals=$steadyIntervals settled=$settled" +
                if (watchAsk) " sameAskDocument=${safety.documentEpoch() == askDocument}" else ""
            return target?.takeIf { !preDraw && (settled || confirmed) }
        }
    }

    /** The editor and workspace sheet can change the floating card's screen position.
     * A child's visible rectangle does not account for its siblings or an ongoing resize. */
    private fun cardTarget(activity: MiniBrowserHostInstrumentation.FixtureActivity, kit: View,
                           button: View, document: Long): CardTarget? {
        if (button.rootView !== activity.window.decorView || !button.hasWindowFocus() ||
            !button.isShown || !button.isEnabled || !button.isClickable || !button.hasOnClickListeners() ||
            !button.isLaidOut || generateSequence(button) { it.parent as? View }.any { it.isLayoutRequested }) return null
        if (Build.VERSION.SDK_INT >= 30 && button.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != false) return null
        if (button.width <= 0 || button.height <= 0) return null
        val hit = Rect()
        if (!button.getGlobalVisibleRect(hit) || hit.isEmpty) return null
        if (!button.getLocalVisibleRect(hit) || hit.isEmpty) return null
        val screen = IntArray(2).also(button::getLocationOnScreen)
        hit.offset(screen[0], screen[1])
        val window = Rect().also(button::getWindowVisibleDisplayFrame)
        if (!window.contains(hit)) return null
        val workspace = activity.web.parent as MiniBrowserWorkspace
        val options = workspace.options()
        if (options.isShown) {
            options.getLocationOnScreen(screen)
            if (Rect(screen[0], screen[1], screen[0] + options.width, screen[1] + options.height)
                    .contains(hit.centerX(), hit.centerY())) return null
        }
        // CaptureSafeFrame dispatches this area to the workspace before the Kit sees DOWN.
        (kit.parent as View).getLocationOnScreen(screen)
        val capture = declared(workspace, "protectedCapture") as Rect
        if (capture.contains(hit.centerX() - screen[0], hit.centerY() - screen[1])) return null
        return CardTarget(button, hit, window, document)
    }

    // Only this Kit view uses reduced motion while opening the shipped menu and prompt.
    // Settle card placement before measuring the physical tap, and restore even on failure.
    internal fun <T> withMenuMotion(instrumentation: Instrumentation, kit: View, open: () -> T): T {
        val previous = ui(instrumentation) { declared(kit, "reducedMotion") as Boolean }
        try {
            ui(instrumentation) { B39.call(kit, "setReducedMotion", true) }
            return open()
        } finally {
            ui(instrumentation) { B39.call(kit, "setReducedMotion", previous) }
        }
    }

    private fun openDrivePrompt(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any,
        handoff: MiniDriveHandoff, tab: String, guardedPage: String): AlertDialog {
        fun samePage(): Boolean {
            val snapshot = checkNotNull(B39.call(controller, "getSnapshot"))
            val current = PersonalBrowserSession.registry(activity).knownPage(tab)
            return B39.call(snapshot, "getSelectedTabId") == tab && current?.loading == false &&
                current.title == "A26 media ready" && current.address == "$guardedPage#reference"
        }
        var state = ""
        val diagnostics = CardAdvances()
        val card = ui(instrumentation) { CardReadiness(activity, adapter.view()) }
        val target = await(instrumentation, "The mini page never became interactive before its Drive menu",
            { "$state ${card.history()} ${diagnostics.summary()}" }) {
            // The Kit decides which rows to create at open time. A visible Gecko surface alone
            // does not establish that the selected Personal tab has its HTTPS address yet.
            val page = checkNotNull(B39.call(controller, "getSnapshot"))
            val selected = B39.call(page, "getSelectedTabId") == tab
            val current = PersonalBrowserSession.registry(activity).knownPage(tab)
            val address = current?.address
            val stopped = current?.loading == false && current.title == "A26 media ready"
            val fragment = address?.endsWith("#reference") == true
            val network = MiniDriveAddress.forGuardedEntry(address) == guardedPage
            val eligible = fragment && network
            val menu = declared(adapter.view(), "menu") as View
            val sample = card.sample(menu, selected && eligible && stopped &&
                B39.call(page, "getPageVisible") == true && adapter.watchPageVisible(), forTap = true,
                diagnostics = diagnostics)
            state = "selected=$selected eligible=$eligible stopped=$stopped fragment=$fragment network=$network ${card.detail}"
            sample
        }
        tapDrivePoint(instrumentation, floatArrayOf(target.hit.exactCenterX(), target.hit.exactCenterY()))
        val label = activity.resources.getIdentifier("mini_let_claude_drive", "string", activity.packageName)
        check(label != 0)
        state = ""
        var sawMenu = false
        var sawRow = false
        var sawFocus = false
        val rowReply = ui(instrumentation) { WorkspaceReply<Pair<View, List<Float>>>(activity, target.document) }
        val point = await(instrumentation, "The shipped Let Claude drive menu item did not appear", { state }) {
            // Follow the Kit's live look. Only the menu owned by this mini can supply the row.
            val menus = checkNotNull(declared(adapter.view(), "menus"))
            val v12 = MiniLook.enabled(activity)
            val popup = declared(menus, "popup") as? PopupWindow
            val sheet = declared(menus, "sheet") as? Dialog
            val root = if (v12) sheet?.takeIf { it.isShowing }?.window?.decorView
                else popup?.takeIf { it.isShowing }?.contentView
            val row = root?.let { view ->
                findDriveView(view) { it is TextView && it.text.toString() == activity.getString(label) }
            }
            sawMenu = sawMenu || root != null
            sawRow = sawRow || row != null
            sawFocus = sawFocus || row?.hasWindowFocus() == true
            val sameDocument = card.sameDocument(target.document)
            val unchanged = samePage()
            if (!v12 && root != null) check(popup?.animationStyle == 0) {
                "The shipped Drive popup did not use the Kit's reduced motion setting"
            }
            state = "v12=$v12 popup=${popup?.isShowing == true} sheet=${sheet?.isShowing == true} " +
                "focused=${root?.hasWindowFocus() == true} row=${row != null} ownerFocus=${activity.hasWindowFocus()} " +
                "sawMenu=$sawMenu sawRow=$sawRow sawFocus=$sawFocus sameDocument=$sameDocument samePage=$unchanged"
            if (!sameDocument || !card.workspaceReady() || !unchanged || row == null || !row.isShown ||
                !row.isEnabled || !row.isClickable || row.width <= 0 || row.height <= 0) {
                rowReply.observed(null)
                return@await null
            }
            // Scroll as soon as the real menu has measured the row. Its own window can take
            // focus later. Only a focused, actually visible row may supply the physical tap.
            row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true)
            val hit = if (row.hasWindowFocus() && row.getLocalVisibleRect(Rect())) drivePoint(row) else null
            val settled = rowReply.observed(hit?.let { row to it.toList() })
            state += " rowSettled=$settled"
            hit?.takeIf { settled }
        }
        tapDrivePoint(instrumentation, point)
        var sawPending = false
        var sawPrompt = false
        return await(instrumentation, "The Drive confirmation did not retain the original focused owner and workspace", { state }) {
            val dialog = declared(handoff, "prompt") as? AlertDialog
            val confirm = dialog?.getButton(AlertDialog.BUTTON_POSITIVE)
            val sameDocument = card.sameDocument(target.document)
            val ready = card.workspaceReady()
            val unchanged = samePage()
            // The prompt owns window focus here. Its Activity must still be the resumed owner.
            val owner = activity.resumed && !activity.isFinishing && !activity.isDestroyed
            sawPending = sawPending || declared(handoff, "pendingAction") != null
            sawPrompt = sawPrompt || dialog?.isShowing == true
            state = "sawPending=$sawPending sawPrompt=$sawPrompt focused=${confirm?.hasWindowFocus() == true} " +
                "sameDocument=$sameDocument ready=$ready samePage=$unchanged owner=$owner"
            dialog?.takeIf { sameDocument && ready && unchanged && owner && it.isShowing &&
                confirm != null && confirm.hasWindowFocus() && confirm.isShown && confirm.width > 0 && confirm.height > 0 }
        }
    }

    private fun drivePromptYieldsToWorkspaceSheet(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, handoff: MiniDriveHandoff, prompt: AlertDialog) {
        workspaceScript(instrumentation, activity, "document.getElementById('approval').showModal()")
        await(instrumentation, "The mini Drive prompt covered a newly opened workspace approval") {
            true.takeIf { !prompt.isShowing }
        }
        ui(instrumentation) { check(declared(handoff, "pendingAction") == null) { "Obscuration left a deferred Drive tap armed" } }
        check(workspaceScript(instrumentation, activity, "document.getElementById('approval').open") == "true")
        val fractions = JSONArray(workspaceScript(instrumentation, activity,
            "(() => { const r=document.getElementById('approve').getBoundingClientRect(); return [(r.left+r.width/2)/innerWidth,(r.top+r.height/2)/innerHeight]; })()"))
        val point = ui(instrumentation) {
            val screen = IntArray(2).also(activity.web::getLocationOnScreen)
            floatArrayOf(screen[0] + (fractions.getDouble(0) * activity.web.width).toFloat(),
                screen[1] + (fractions.getDouble(1) * activity.web.height).toFloat())
        }
        tapDrivePoint(instrumentation, point)
        await(instrumentation, "The real approval button did not receive input after the mini prompt yielded") {
            true.takeIf { activity.web.title == "Approval tapped" }
        }
        check(workspaceScript(instrumentation, activity, "document.getElementById('approval').open") == "false") {
            "The approval tap left the workspace sheet open"
        }
        ui(instrumentation) {
            check(!prompt.isShowing && declared(handoff, "pendingAction") == null) {
                "The approval tap reopened Drive or left a deferred action armed"
            }
        }
    }

    private fun workspaceScript(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, script: String): String {
        val reply = CompletableFuture<String>()
        ui(instrumentation) { activity.web.evaluateJavascript(script, reply::complete) }
        return reply.get(5, TimeUnit.SECONDS)
    }

    private fun findDriveView(root: View, predicate: (View) -> Boolean): View? {
        if (predicate(root)) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            findDriveView(root.getChildAt(index), predicate)?.let { return it }
        }
        return null
    }

    private fun drivePoint(view: View): FloatArray {
        check(view.isShown && view.width > 0 && view.height > 0)
        val bounds = Rect()
        check(view.getGlobalVisibleRect(bounds) && !bounds.isEmpty)
        // A scrolled row can be clipped. Inject inside its visible portion in screen coordinates.
        check(view.getLocalVisibleRect(bounds) && !bounds.isEmpty)
        val screen = IntArray(2).also(view::getLocationOnScreen)
        return floatArrayOf(screen[0] + bounds.exactCenterX(), screen[1] + bounds.exactCenterY())
    }

    // sendPointerSync delivers each event. Observe the actual menu or prompt immediately,
    // without waiting for unrelated Gecko, media and IME work to drain the entire queue.
    private fun tapDrivePoint(instrumentation: Instrumentation, point: FloatArray) {
        val down = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEach { action ->
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point[0], point[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    private fun declared(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(target)
    }

    private fun <T> await(instrumentation: Instrumentation, failure: String,
                          detail: (() -> String)? = null, resolve: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            ui(instrumentation, resolve)?.let { return it }
            SystemClock.sleep(50)
        }
        error(if (detail == null) failure else "$failure (${detail()})")
    }

    private fun <T> ui(instrumentation: Instrumentation, action: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(action)) }
        return result.get().getOrThrow()
    }
}
