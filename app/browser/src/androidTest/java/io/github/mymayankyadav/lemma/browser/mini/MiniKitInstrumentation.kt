package io.github.mymayankyadav.lemma.browser.mini

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.guard.AuditDestination
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.GuardedDriveActivity
import org.lemma.browser.guard.GuardedDriveEntry
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.shell.ManualTabView
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import java.lang.reflect.InvocationHandler
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
        try {
            val adapter = await(instrumentation, "The A24 adapter did not install") {
                MiniBrowserLayer.find(activity)?.let { declared(it, "kit") as MiniBrowserKit }
            }
            val controller = ui(instrumentation) { checkNotNull(B39.call(adapter.view(), "getController")) }
            personalTransferAndPrivateAdmission(instrumentation, activity, adapter, controller)
            closingFullGuardSetupReleasesRegistry(instrumentation, activity, adapter)
            opensSharedOmniboxWhenPackaged(instrumentation, activity, adapter, controller)
            watchPausesOnBubbleLeaveAndLock(instrumentation, activity, adapter, controller)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) letClaudeDriveHandsOff(instrumentation, activity)
        } finally {
            ui(instrumentation, activity::finish)
            instrumentation.waitForIdleSync()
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
        ui(instrumentation) { check(adapter.show(Mode.FLOAT, null)) }
        await(instrumentation, "The mini page did not become visible before opening the shared omnibox") {
            val state = checkNotNull(B39.call(controller, "getSnapshot"))
            true.takeIf { B39.call(state, "getPageVisible") == true }
        }
        ui(instrumentation) { check((declared(adapter.view(), "address") as View).performClick()) }
        await(instrumentation, "The B28 overlay did not open inside the mini card") {
            val overlay = adapter.view().findViewById<View>(overlayId)?.takeIf { it.isShown && it.width > 0 } ?: return@await null
            val input = overlay.findViewById<EditText>(inputId) ?: return@await null
            check(overlay.width <= adapter.view().width)
            true.takeIf { input.selectionStart == 0 && input.selectionEnd == input.length() }
        }
        ui(instrumentation) {
            check(adapter.show(Mode.BUBBLE, null))
            check(adapter.view().findViewById<View>(overlayId) == null) { "The shared omnibox survived mini minimisation" }
        }
    }

    private fun watchPausesOnBubbleLeaveAndLock(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any) {
        val installed = CompletableFuture<WebExtension>()
        ui(instrumentation) {
            B39.installWatch(InstalledDriveRuntime.personalRuntime(activity), NetworkAudit {}).accept(
                { extension -> installed.complete(requireNotNull(extension)) },
                { error -> installed.completeExceptionally(requireNotNull(error)) },
            )
        }
        val extension = installed.get(15, TimeUnit.SECONDS)
        listOf<Pair<String, () -> Unit>>(
            "bubble" to { adapter.show(Mode.BUBBLE, null); Unit },
            "leave" to { activity.layer.onPause() },
            "lock" to { adapter.setPhoneLocked(true) },
        ).forEach { (event, leave) ->
            ui(instrumentation) {
                adapter.setPhoneLocked(false)
                activity.layer.onResume()
                check(adapter.show(Mode.FLOAT, null))
            }
            await(instrumentation, "Watch has no visible page for $event") {
                val state = checkNotNull(B39.call(controller, "getSnapshot"))
                true.takeIf { activity.hasWindowFocus() && B39.call(state, "getPageVisible") == true }
            }
            ui(instrumentation) {
                val gecko = B39.call(adapter.view(), "getGeckoView") as GeckoView
                val running = B39.attachWatch(controller, gecko, extension, {}, { _, _ -> true }) { activity.hasWindowFocus() }
                check(B39.call(controller, "resumeWatchFromOwner") == true && declared(running, "started") == true)
                val started = SystemClock.elapsedRealtime()
                leave()
                check(declared(running, "started") == false && SystemClock.elapsedRealtime() - started < 1_000) {
                    "Watch remained active after $event"
                }
                B39.call(controller, "detachWatch")
            }
        }
        ui(instrumentation) { adapter.setPhoneLocked(false); activity.layer.onResume() }
    }

    private fun letClaudeDriveHandsOff(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity) {
        val drive = AtomicReference<AutoCloseable>()
        val component = ComponentName(activity, GuardedDriveActivity::class.java)
        val declaration = activity.packageManager.getActivityInfo(component, 0)
        check(!declaration.exported && declaration.processName == "${activity.packageName}:lemma_drive")
        try {
            ui(instrumentation) {
                check(activity.hasWindowFocus())
                val defaults = RuleDefaults.bundled()
                val origin = checkNotNull(Origin.parse("https://example.invalid"))
                val rule = RuleRequest("fixture-owner", "fixture-phone", "fixture-task", defaults.revision, origin,
                    ActionClass.READ, Preset.READ_ONLY)
                val policy = DrivePolicy(RuleEngine(defaults), rule)
                val host = InvocationHandler { _, method, _ ->
                    when (method.name) {
                        "getOpenFullDrive" -> { handoff: Any ->
                            check(B39.call(handoff, "getTaskId") == "fixture-task")
                            drive.set(GuardedDriveEntry.open(activity, "https://example.invalid/", policy,
                                AuditDestination("fixture-mini-drive", NetworkAudit {})))
                        }
                        else -> null
                    }
                }
                val mini = B39.view(activity, host, { _, _ -> error("The Drive action must not open an omnibox") }, { error("Unexpected Companion") })
                try {
                    B39.call(mini, "letClaudeDrive", "fixture-task")
                    check((B39.call(mini, "getGeckoView") as GeckoView).session == null) { "Drive mounted inside the mini view" }
                } finally {
                    B39.call(mini, "close")
                }
            }
            val deadline = SystemClock.elapsedRealtime() + 8_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val stack = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys activity activities"))
                    .bufferedReader().use { it.readText() }
                if (stack.lineSequence().any { "topResumedActivity" in it && "GuardedDriveActivity" in it }) return
                SystemClock.sleep(100)
            }
            error("Let Claude drive did not open the dedicated guarded Activity")
        } finally {
            ui(instrumentation) { drive.getAndSet(null)?.close() }
        }
    }

    private fun declared(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(target)
    }

    private fun <T> await(instrumentation: Instrumentation, failure: String, resolve: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            ui(instrumentation, resolve)?.let { return it }
            SystemClock.sleep(50)
        }
        error(failure)
    }

    private fun <T> ui(instrumentation: Instrumentation, action: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(action)) }
        return result.get().getOrThrow()
    }
}
