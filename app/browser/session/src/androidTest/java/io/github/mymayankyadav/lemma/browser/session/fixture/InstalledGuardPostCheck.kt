package io.github.mymayankyadav.lemma.browser.session.fixture

import android.app.Activity
import android.app.Instrumentation
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.GuardLease
import org.lemma.browser.agent.StepContext
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.guard.NetworkAuditPhase
import org.lemma.browser.guard.NetworkDecision
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.securefill.FillKind
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises the installed lease with a real Gecko WebRequest and the owner's durable audit outbox. */
object InstalledGuardPostCheck {
    @JvmStatic
    fun verify(instrumentation: Instrumentation, activity: Activity) {
        val page = URI("https://general.fixture.invalid/login")
        val blockedOrigin = "https://postcheck-${UUID.randomUUID().toString().take(8)}.fixture.invalid"
        val defaults = RuleDefaults.bundled()
        val rule = RuleRequest("fixture-owner", "fixture-phone", "fixture-session", defaults.revision,
            checkNotNull(Origin.parse("https://general.fixture.invalid")), ActionClass.SECRET_FILL_CODE, Preset.STANDARD)
        val policy = DrivePolicy(RuleEngine(defaults, passkeyEnabled = true), rule)
        val arrived = CompletableFuture<NetworkDecision>()
        val recorded = CompletableFuture<NetworkDecision>()
        val holdDelivery = AtomicBoolean(true)
        val guardFailed = AtomicBoolean(false)
        val audit = NetworkAudit { decision ->
            if (decision.phase == NetworkAuditPhase.DENIAL && decision.destination == blockedOrigin) {
                check(decision.reason == "unclassified-get")
                arrived.complete(decision)
                // AuditDestination can stage this row in its outbox while the owner sink is unavailable.
                check(!holdDelivery.get()) { "Fixture owner sink is temporarily unavailable" }
                recorded.complete(decision)
            }
        }
        val seat = onMain(instrumentation) {
            InstalledDriveRuntime.open(activity, policy, audit, { true }, { guardFailed.set(true) }, page)
        }.get(30, TimeUnit.SECONDS)
        val session = GeckoSession(GeckoSessionSettings.Builder().usePrivateMode(true).build())
        val step = DriveStep.SecureFill(ElementRef("12345:1", "e1"), FillKind.CODE)
        val context = StepContext(step, "t1", page)

        fun arm(): GuardLease = checkNotNull(onMain(instrumentation) { seat.driveGuard.arm(context) }
            .toCompletableFuture().get(5, TimeUnit.SECONDS))
        fun finish(lease: GuardLease) = onMain(instrumentation) { lease.finish() }
            .toCompletableFuture().get(5, TimeUnit.SECONDS)

        try {
            check(finish(arm())) { "A quiet installed secure-fill lease did not pass its post-check" }
            val lease = arm()
            instrumentation.runOnMainSync {
                val view = GeckoView(activity)
                activity.setContentView(view)
                session.open(seat.runtime)
                view.setSession(session)
                session.loadUri("$blockedOrigin/focus-effect")
            }
            val denied = arrived.get(15, TimeUnit.SECONDS)
            check(!recorded.isDone && !guardFailed.get())
            check(!finish(lease)) { "Secure fill passed while a network denial was staged in the owner outbox" }
            check(!recorded.isDone) { "The fixture completed the owner audit before checking the lease" }
            holdDelivery.set(false)
            check(recorded.get(10, TimeUnit.SECONDS) == denied) { "The staged denial did not reach its owner sink" }

            val retired = arm()
            instrumentation.runOnMainSync { seat.pause() }
            check(!finish(retired)) { "A retired guard scope returned a usable secure-fill proof" }
        } finally {
            holdDelivery.set(false)
            instrumentation.runOnMainSync {
                if (session.isOpen) session.close()
                seat.close()
            }
        }
    }

    private fun <T : Any> onMain(instrumentation: Instrumentation, action: () -> T): T {
        val value = CompletableFuture<T>()
        instrumentation.runOnMainSync {
            try {
                value.complete(action())
            } catch (failure: Exception) {
                value.completeExceptionally(failure)
            }
        }
        return value.join()
    }
}
