package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.graphics.Rect
import android.view.View
import android.view.autofill.AutofillManager
import org.mozilla.geckoview.Autofill
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean

/** Requests a dataset for one already approved Gecko virtual field. Gecko owns delivery. */
internal class AndroidPasswordFill(
    private val activity: Activity,
    private val view: () -> GeckoView?,
    private val tab: (String) -> GeckoSession?,
) : AutoCloseable {
    private class Request(val manager: AutofillManager, val view: GeckoView) {
        val importance = view.importantForAutofill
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
        val ended = AtomicBoolean()
        var started: Request? = null
        finished.whenComplete { _, _ ->
            ended.set(true)
            activity.runOnUiThread {
                started?.let(::retire)
                result.complete(false)
            }
        }
        activity.runOnUiThread {
            val dispatched = runCatching {
                fun allowed() = !closed && !ended.get() && enabled() && stillAuthorized()
                if (pending != null || !allowed()) return@runCatching false
                val gecko = view() ?: return@runCatching false
                val session = tab(tabId) ?: return@runCatching false
                val field = focusedPassword(gecko, session, virtualId) ?: return@runCatching false
                val manager = gecko.context.getSystemService(AutofillManager::class.java)
                    ?.takeIf { it.isEnabled } ?: return@runCatching false

                // Retire any old platform context before advertising this fresh virtual identity.
                manager.cancel()
                val request = Request(manager, gecko)
                started = request
                pending = request
                gecko.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                val bounds = Rect(field.screenRect)
                if (bounds.isEmpty || focusedPassword(gecko, session, virtualId) !== field || pending !== request ||
                    view() !== gecko || tab(tabId) !== session || !allowed()
                ) {
                    return@runCatching false
                }
                manager.requestAutofill(gecko, virtualId, bounds)
                true
            }.getOrDefault(false)
            if (!dispatched) started?.let(::retire)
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

    private fun retire(request: Request) {
        if (pending !== request) return
        pending = null
        request.view.importantForAutofill = request.importance
        runCatching { request.manager.cancel() }
    }

    override fun close() = activity.runOnUiThread {
        closed = true
        pending?.let(::retire)
    }
}
