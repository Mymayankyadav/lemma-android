package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import io.github.mymayankyadav.lemma.browser.OwnerLinkPrompt
import io.github.mymayankyadav.lemma.browser.R
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBindingInstrumentation.Fixture
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Revocation
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.SiteEntry
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Source
import org.lemma.browser.agent.DriveMode
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.GeckoDriveBrowser
import org.lemma.browser.approvals.DriveSetupPreset
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.LemmaTokens
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.guard.NetworkAuditPhase
import org.lemma.browser.guard.NetworkDecision
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Exercises an actual main-frame load through the installed strict guard and the live grant store. */
internal object SiteAccessNavigationInstrumentation {
    fun run(instrumentation: Instrumentation, activity: Activity, fixture: Fixture) {
        val ui = Ui(instrumentation)
        await("The owner fixture never gained window focus") { ui.run { activity.hasWindowFocus() } }
        OwnerLinkLoopback(activity.cacheDir, host = OwnerLinkHost.SITE_ACCESS).use { http ->
            checkFixtureOrigins(http)
            val source = checkNotNull(SessionPage.origin(http.source))
            val sourceGrant = ui.run { fixture.request(source.value) }
            press(ui, activity, "Approve with passkey", "The HTTPS source grant did not open a phone approval")
            check(sourceGrant.get(10, TimeUnit.SECONDS).getString("status") == "granted")
            http.checkSourceHandshake()
            checkNavigation(activity, fixture, http, ui)
        }
    }

    // The Kit rejects the old numeric host. Both real socket ports must survive canonicalization.
    private fun checkFixtureOrigins(http: OwnerLinkLoopback) {
        for (address in listOf(http.source, http.destination)) {
            val port = address.port
            val expected = checkNotNull(Origin.parse("https://site-access.localhost:$port"))
            check(SessionPage.origin(address) == expected)
            check(Origin.parse("https://127.0.0.1:$port") == null)
        }
        check(http.source.port != http.destination.port)
    }

    private fun checkNavigation(activity: Activity, fixture: Fixture, http: OwnerLinkLoopback, ui: Ui) {
        val from = checkNotNull(SessionPage.origin(http.source))
        val to = checkNotNull(SessionPage.origin(http.destination))
        check(from != to)
        val audit = CopyOnWriteArrayList<NetworkDecision>()
        var mode = DriveMode.STOPPED
        var failed = false
        fun visible() = activity.hasWindowFocus() && !fixture.binding.obscuresPage() && !failed
        fun current() = visible() && mode == DriveMode.DRIVING
        val policy = DrivePolicy(fixture.engine, fixture.inputs(from, ActionClass.READ).request)
        val runtime = ui.run {
            GeckoRuntime.create(activity.applicationContext, GeckoRuntimeSettings.Builder()
                .arguments(arrayOf("-profile", http.profile.absolutePath)).build())
        }
        try {
            val guarded = ui.run {
                InstalledDriveRuntime.openForFixture(activity, runtime, policy, NetworkAudit { audit.add(it) },
                    ::visible, { failed = true }, http.source)
            }.get(20, TimeUnit.SECONDS)
            val offers = mutableListOf<GeckoDriveBrowser.OwnerOpen>()
            try {
                val prompt = ui.run { OwnerLinkPrompt(activity) }
                var delivery: CompletableFuture<Boolean>? = null
                val seat = ui.run {
                    lateinit var seat: GeckoKitSeat
                    seat = GeckoKitSeat(activity, runtime, guarded.pageMap, http.source, LemmaTokens.warmPaper, fixture.engine,
                        fixture::inputs, ::classifyBrowserTarget, guarded.driveGuard, { }, { it == http.source },
                        { false }, { _, _ -> }, { }, onOwnerOpen = { offer ->
                            offers.add(offer)
                            prompt.show(offer.address) { delivery = seat.openOwnerLink(guarded, offer, ::current) }
                        })
                    seat.observeState({ mode = it.mode }, { }, { })
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(seat.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                        addView(prompt, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
                    })
                    val preset = DriveSetupPreset("research", "Research", emptyList())
                    seat.showSetup(DriveSetupRequest("Claude", from.value, "Read the catalogue", listOf(preset), preset.id, 15)) { true }
                    seat
                }
                try {
                    press(ui, activity, "Start", "The real guarded seat did not start")
                    fun click(name: String): GeckoDriveBrowser.OwnerOpen? {
                        val ref = link(ui, seat, fixture, name)
                        val receipt = ui.run {
                            offers.clear()
                            prompt.dismiss()
                            seat.run(fixture.work(), listOf(DriveStep.Click(ref)))
                        }.get(10, TimeUnit.SECONDS)
                        // The seat returns the ACT receipt (AB34): BLOCKED is the row "refused" with code "denied",
                        // PAUSED is the row "paused". Anything else (an "applied" row) means the click navigated.
                        val rows = receipt.payload().getJSONArray("results")
                        val row = rows.getJSONObject(0)
                        val blocked = row.getString("outcome") == "refused" && row.optString("code") == "denied"
                        val paused = row.getString("outcome") == "paused"
                        check(rows.length() == 1 && (blocked || paused)) {
                            "The AI click performed the owner navigation directly"
                        }
                        return ui.run {
                            offers.singleOrNull()?.also {
                                check(mode == DriveMode.DRIVING && prompt.isShown) { "The finished batch retired the owner's visible choice" }
                            }
                        }
                    }
                    fun open(offer: GeckoDriveBrowser.OwnerOpen): Boolean = ui.run {
                        check(offers.single() === offer && prompt.isShown)
                        delivery = null
                        val button = checkNotNull(findButton(prompt, activity.getString(R.string.lemma_browser_open_owner_link)))
                        check(button.performClick())
                        checkNotNull(delivery)
                    }.get(15, TimeUnit.SECONDS)

                    check(click("Cross origin book") == null && http.destinationRequests.get() == 0)
                    press(ui, activity, "Approve with passkey", "The blocked Gecko link did not request site access")
                    var granted: SiteEntry? = null
                    await("The Gecko link grant did not reach the live store") {
                        granted = ui.run { fixture.list() }.get(5, TimeUnit.SECONDS).singleOrNull { it.origin() == to.value }
                        granted != null
                    }
                    val grant = checkNotNull(granted)
                    val first = checkNotNull(click("Cross origin book"))
                    check(first.address == http.destination && http.destinationRequests.get() == 0)
                    check(open(first)) { "The granted site did not complete its audited Gecko main-frame load" }
                    check(http.destinationRequests.get() == 1)
                    check(audit.any { it.phase == NetworkAuditPhase.PRE_RELEASE && it.reason == "owner-open" &&
                        it.initiator == from.value && it.destination == to.value })
                    check(!ui.run { seat.openOwnerLink(guarded, first, ::current) }.get(5, TimeUnit.SECONDS)) {
                        "The same owner choice was reusable"
                    }

                    val back = checkNotNull(click("Back to source"))
                    check(back.address == http.source && open(back)) { "The fixture did not return to its source document" }
                    val stale = checkNotNull(click("Cross origin book"))
                    val revoke = ui.run { fixture.revoke(Revocation(grant.grantId(), null), Source.WEB) }
                    check(revoke.get(10, TimeUnit.SECONDS).getString("status") == "revoked")
                    check(!open(stale)) { "Revoke did not invalidate an exact link offer from the current document" }
                    check(click("Cross origin book") == null && http.destinationRequests.get() == 1) {
                        "The revoked origin received a second request"
                    }
                    check(!failed) { "The installed strict guard lost its active scope" }
                    ui.run { fixture.binding.cancelPending() }
                } finally {
                    ui.run { seat.close() }
                }
            } finally {
                ui.run { guarded.close() }
            }
        } finally {
            ui.run { runtime.shutdown() }
        }
    }

    private fun link(ui: Ui, seat: GeckoKitSeat, fixture: Fixture, name: String): ElementRef {
        var target: ElementRef? = null
        await("Gecko did not map the expected site-access link $name") {
            val mapped = runCatching { ui.run { seat.read(fixture.work()) }.get(4, TimeUnit.SECONDS).data }.getOrNull()
            if (mapped != null) {
                val elements = mapped.optJSONArray("elements")
                if (elements != null) for (i in 0 until elements.length()) {
                    val item = elements.getJSONObject(i)
                    if (item.optString("name") == name) target = ElementRef(mapped.getString("id"), item.getString("ref"))
                }
            }
            target != null
        }
        return checkNotNull(target)
    }

    private class Ui(private val instrumentation: Instrumentation) {
        fun <T> run(action: () -> T): T {
            var answer: Result<T>? = null
            instrumentation.runOnMainSync { answer = runCatching(action) }
            return checkNotNull(answer).getOrThrow()
        }
    }

    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!ready()) {
            check(SystemClock.uptimeMillis() < deadline) { message }
            SystemClock.sleep(25)
        }
    }

    private fun press(ui: Ui, activity: Activity, label: String, failure: String) = await(failure) {
        ui.run {
            val button = findButton(activity.findViewById(android.R.id.content), label)
            button?.isEnabled == true && button.performClick()
        }
    }

    private fun findButton(view: View, label: String): Button? {
        if (view is Button && view.text.toString() == label) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findButton(view.getChildAt(i), label)?.let { return it }
        return null
    }
}
