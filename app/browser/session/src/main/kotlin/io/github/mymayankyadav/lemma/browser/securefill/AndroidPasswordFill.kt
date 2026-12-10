package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.ComponentName
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.autofill.AutofillManager
import io.github.mymayankyadav.lemma.browser.session.TrustedBrowserPrompt
import org.lemma.browser.agent.DriveGeckoView
import org.mozilla.geckoview.Autofill
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** Requests a dataset for one already approved Gecko virtual field. Gecko owns delivery. */
internal class AndroidPasswordFill(
    private val activity: Activity,
    private val view: () -> GeckoView?,
    private val tab: (String) -> GeckoSession?,
) : AutoCloseable {
    private class Request(val manager: AutofillManager, val view: GeckoView, val tabId: String, val session: GeckoSession,
        val service: ComponentName?, val authority: AutofillRequestAuthority, val gate: AutofillPromptGate) {
        val importance = view.importantForAutofill
        var callback: AutofillManager.AutofillCallback? = null
    }

    // All platform state here is confined to the Activity thread.
    private var pending: Request? = null
    private var closed = false

    fun request(
        tabId: String,
        virtualId: Int,
        enabled: () -> Boolean,
        stillAuthorized: () -> Boolean,
        finished: CompletionStage<Unit>,
    ): CompletionStage<Boolean> {
        val result = CompletableFuture<Boolean>()
        val authority = AutofillRequestAuthority({ !closed && enabled() }, stillAuthorized)
        var started: Request? = null
        finished.whenComplete { _, _ ->
            authority.retire()
            activity.runOnUiThread {
                started?.let(::retire)
                result.complete(false)
            }
        }
        activity.runOnUiThread {
            val dispatched = runCatching {
                if (pending != null || !authority.canDispatch()) return@runCatching false
                val gecko = view() ?: return@runCatching false
                val session = tab(tabId) ?: return@runCatching false
                val field = focusedPassword(gecko, session, virtualId) ?: return@runCatching false
                val platformId = if (gecko is DriveGeckoView) {
                    gecko.platformPasswordId(virtualId) ?: return@runCatching false
                } else virtualId
                val manager = gecko.context.getSystemService(AutofillManager::class.java)
                    ?.takeIf { it.isEnabled } ?: return@runCatching false

                // Retire any old platform context before advertising this fresh virtual identity.
                manager.cancel()
                val service = if (Build.VERSION.SDK_INT >= 28) manager.autofillServiceComponentName else null
                val request = Request(manager, gecko, tabId, session, service, authority,
                    AutofillPromptGate(service?.flattenToString(), activity.taskId, SystemClock.elapsedRealtime() + 120_000))
                started = request
                pending = request
                gecko.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                request.callback = object : AutofillManager.AutofillCallback() {
                    override fun onAutofillEvent(view: View, childId: Int, event: Int) {
                        if (pending !== request || view !== gecko || childId != platformId) return
                        when (event) {
                            EVENT_INPUT_SHOWN -> request.gate.inputShown()
                            EVENT_INPUT_HIDDEN -> request.gate.inputHidden()
                            EVENT_INPUT_UNAVAILABLE -> retire(request)
                        }
                    }
                }.also(manager::registerCallback)
                val bounds = Rect(field.screenRect)
                if (bounds.isEmpty || focusedPassword(gecko, session, virtualId) !== field || pending !== request ||
                    view() !== gecko || tab(tabId) !== session || !authority.canDispatch()
                ) {
                    return@runCatching false
                }
                manager.requestAutofill(gecko, platformId, bounds)
                pending === request && authority.canMaintainPrompt()
            }.getOrDefault(false)
            if (!dispatched) {
                authority.retire()
                started?.let(::retire)
            }
            result.complete(dispatched)
        }
        return result
    }

    private fun focusedPassword(view: GeckoView, session: GeckoSession, virtualId: Int): Autofill.Node? {
        if (activity.isFinishing || activity.isDestroyed || activity.isInPictureInPictureMode ||
            !view.isAttachedToWindow || !view.isShown || !view.hasWindowFocus() || !view.isFocused ||
            view.rootView !== activity.window.decorView || view.session !== session || !session.isOpen
        ) return null
        val autofill = session.autofillSession
        return autofill.focused?.takeIf { it.hint == Autofill.Hint.PASSWORD && autofill.focusedData?.id == virtualId }
    }

    fun cancel() = activity.runOnUiThread { pending?.let(::retire) }

    fun trustedPromptHasFocus(): Boolean {
        // On Android 11 and 12 the dropdown takes window focus without starting an Activity.
        // Foreign vault authentication still requires the public task visibility signal.
        if (Build.VERSION.SDK_INT < 30) return false
        val request = pending ?: return false
        return runCatching {
            val selected = request.manager.autofillServiceComponentName
            val manager = activity.getSystemService(ActivityManager::class.java) ?: return@runCatching false
            val info = manager.appTasks.mapNotNull { runCatching { it.taskInfo }.getOrNull() }
                .firstOrNull { it.taskId == activity.taskId } ?: return@runCatching false
            val top = info.topActivity
            val keyguard = activity.getSystemService(KeyguardManager::class.java) ?: return@runCatching false
            val power = activity.getSystemService(PowerManager::class.java) ?: return@runCatching false
            // A verified vault UI may own focus. Gecko revalidates the field before delivering any value.
            val current = !activity.isFinishing && !activity.isDestroyed && request.authority.canMaintainPrompt() &&
                view() === request.view && tab(request.tabId) === request.session &&
                request.view.session === request.session && request.session.isOpen
            val hostOnTop = top == activity.componentName
            val visible = if (Build.VERSION.SDK_INT >= 32) info.isVisible
                else hostOnTop && TrustedBrowserPrompt.hostForeground(activity)
            val providerOnTop = Build.VERSION.SDK_INT >= 32 && top != null &&
                top.packageName == request.service?.packageName
            request.gate.owns(SystemClock.elapsedRealtime(), current,
                power.isInteractive && !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked,
                !activity.isInMultiWindowMode && !activity.isInPictureInPictureMode,
                selected?.flattenToString(), info.taskId, visible, hostOnTop, providerOnTop)
        }.getOrDefault(false)
    }

    private fun retire(request: Request) {
        if (pending !== request) return
        pending = null
        request.authority.retire()
        request.gate.retire()
        request.callback?.let { runCatching { request.manager.unregisterCallback(it) } }
        request.view.importantForAutofill = request.importance
        runCatching { request.manager.cancel() }
    }

    override fun close() = activity.runOnUiThread {
        closed = true
        pending?.let(::retire)
    }
}
