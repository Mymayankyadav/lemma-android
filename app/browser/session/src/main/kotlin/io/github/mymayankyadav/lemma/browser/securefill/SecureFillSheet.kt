package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import io.github.mymayankyadav.lemma.browser.session.LineNative
import org.lemma.browser.approvals.look.LineButtons
import org.lemma.browser.approvals.look.LineRows
import org.lemma.browser.approvals.look.LineSheet
import org.lemma.browser.approvals.look.LineTypes
import org.lemma.browser.approvals.look.LineWords
import org.lemma.browser.approvals.look.lineWords
import org.lemma.browser.rules.Origin
import org.lemma.browser.securefill.FillChoice
import org.lemma.browser.securefill.FillKind
import org.lemma.browser.securefill.FillSheet
import org.lemma.browser.securefill.FillSheetRequest
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** Presents only the site's origin and the masked information supplied by the Kit. */
internal class SecureFillSheet(
    private val activity: Activity,
    private val task: String,
    private val allows: (Origin, FillKind) -> Boolean,
) : FillSheet {
    private class Review(val dialog: Dialog) {
        fun dismiss() {
            if (dialog is LineSheet) dialog.dismissImmediately() else dialog.dismiss()
        }
        val reply = CompletableFuture<FillChoice>()
        var approvalChosen = false
        var focusDeadline = SystemClock.uptimeMillis() + 400
        var observedFocus = false
    }

    /** Values come only from the trusted request. The secret and the page title never enter this dialog. */
    private inner class Prompt(site: String, sender: String?, mask: String?) {
        private val code = sender != null
        private val time = activity.lineWords("", LineTypes.second, LineWords.quiet)
        private val approve = LineButtons.button(activity, "Fill with passkey") {}
        private val takeOver = LineButtons.button(activity, "I’ll type it", LineButtons.Style.SECOND) {}
        private val refuse = LineButtons.button(activity, "Not me", LineButtons.Style.NOTE) {}
        val buttons = mapOf(approve to FillChoice.APPROVE, takeOver to FillChoice.YOUR_TURN,
            refuse to FillChoice.DECLINE)
        private val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val gap = (10 * resources.displayMetrics.density).toInt()
            addView(time)
            addView(LineRows.fact(activity, "Site", site))
            if (sender != null) {
                addView(LineRows.fact(activity, "Code from", sender))
                addView(LineRows.fact(activity, "Code", checkNotNull(mask)))
            } else {
                addView(LineRows.fact(activity, "Account", "Saved on this phone"))
            }
            addView(LineRows.fact(activity, "Requested for", task))
            addView(activity.lineWords("Your phone fills it. The assistant never sees it.", LineTypes.read))
            for (button in buttons.keys) {
                addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = gap
                })
            }
        }
        val dialog = LineSheet(activity, if (code) "Fill one-time code" else "Sign in to " +
            site.removePrefix("https://") + "?", body)

        fun remaining(millis: Long) {
            val seconds = (millis + 999) / 1_000
            time.text = String.format(Locale.ROOT, "Needs you  ·  %d:%02d left", seconds / 60, seconds % 60)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var visible: Review? = null

    override fun show(request: FillSheetRequest, finished: CompletionStage<Unit>): CompletionStage<FillChoice> {
        val site = request.site.value
        val code = request.kind == FillKind.CODE
        val sender = request.sender
        val expiresAtMillis = request.codeExpiresAtMillis
        val maskedCode = request.maskedCode
        fun current() = allows(request.site, request.kind) && !finished.toCompletableFuture().isDone
        if (visible != null || !current() || !activity.hasWindowFocus()) {
            return CompletableFuture.completedFuture(FillChoice.YOUR_TURN)
        }
        if (code && (sender == null || expiresAtMillis == null || maskedCode != "••••")) {
            return CompletableFuture.completedFuture(FillChoice.DECLINE)
        }
        val prompt = if (LineNative.available(activity)) {
            Prompt(site, sender.takeIf { code }, maskedCode.takeIf { code })
        } else null
        val dialog = prompt?.dialog ?: AlertDialog.Builder(activity)
            .setTitle(if (code) "Fill one-time code" else "Fill saved password")
            .setMessage(site)
            .setPositiveButton("Approve with passkey", null)
            .setNeutralButton("I’ll do it myself", null)
            .setNegativeButton("Don’t", null)
            .create()
        val review = Review(dialog)
        visible = review
        dialog.setOnDismissListener {
            if (!review.approvalChosen) settle(review, FillChoice.DECLINE)
        }
        finished.whenComplete { _, _ ->
            if (Looper.myLooper() == Looper.getMainLooper()) settle(review, FillChoice.DECLINE)
            else main.post { settle(review, FillChoice.DECLINE) }
        }
        if (visible !== review) return review.reply
        try {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            val shown = SystemClock.uptimeMillis()
            val timeout = shown + 120_000
            val choices = mapOf(AlertDialog.BUTTON_POSITIVE to FillChoice.APPROVE,
                AlertDialog.BUTTON_NEUTRAL to FillChoice.YOUR_TURN, AlertDialog.BUTTON_NEGATIVE to FillChoice.DECLINE)
            val buttons: Map<View, FillChoice> = prompt?.buttons ?:
                choices.mapKeys { (id, _) -> (dialog as AlertDialog).getButton(id) }
            for ((button, choice) in buttons) {
                button.isEnabled = false
                button.filterTouchesWhenObscured = true
                button.setOnClickListener {
                    val now = SystemClock.uptimeMillis()
                    val focused = dialog.window?.decorView?.hasWindowFocus() == true &&
                        (prompt == null || prompt.dialog.acceptingInput)
                    if (visible === review && focused && current() && now in (shown + 400) until timeout &&
                        (expiresAtMillis == null || System.currentTimeMillis() < expiresAtMillis)) {
                        if (choice == FillChoice.APPROVE) {
                            review.approvalChosen = true
                            review.focusDeadline = now + 1_000
                            review.dismiss()
                            afterDismissal(review, ::current, minOf(timeout, now + 1_000))
                        } else settle(review, choice)
                    }
                }
            }
            fun tick() {
                if (visible !== review || review.approvalChosen) return
                val now = SystemClock.uptimeMillis()
                val codeLeft = expiresAtMillis?.minus(System.currentTimeMillis())
                if (!current() || now >= timeout || codeLeft != null && codeLeft <= 0) {
                    settle(review, FillChoice.DECLINE)
                    return
                }
                if (prompt != null) prompt.remaining(minOf(timeout - now, codeLeft ?: Long.MAX_VALUE))
                else (dialog as AlertDialog).setMessage(buildString {
                    append(site)
                    if (code && codeLeft != null) {
                        val seconds = (codeLeft + 999) / 1_000
                        append("\n\nCode from ").append(sender).append("\n").append(maskedCode)
                        append("\nExpires in ").append(seconds / 60).append(':')
                        append(String.format(Locale.ROOT, "%02d", seconds % 60))
                    }
                    append("\n\nRequested for ").append(task)
                })
                if (now >= shown + 400) buttons.keys.forEach { it.isEnabled = true }
                main.postAtTime(::tick, review, minOf(timeout, if (now < shown + 400) shown + 400 else now + 1_000))
            }
            tick()
        } catch (_: RuntimeException) {
            settle(review, FillChoice.DECLINE)
        }
        return review.reply
    }

    private fun afterDismissal(review: Review, current: () -> Boolean, deadline: Long) {
        if (visible !== review) return
        val now = SystemClock.uptimeMillis()
        if (!current() || now >= deadline) settle(review, FillChoice.DECLINE)
        else if (activity.hasWindowFocus()) settle(review, FillChoice.APPROVE)
        else main.postAtTime({ afterDismissal(review, current, deadline) }, review, now + 20)
    }

    private fun settle(review: Review, choice: FillChoice) {
        if (visible !== review) return
        visible = null
        main.removeCallbacksAndMessages(review)
        runCatching { review.dismiss() }
        review.reply.complete(choice)
    }

    fun trustedPromptHasFocus(): Boolean {
        val review = visible ?: return false
        if (review.dialog.window?.decorView?.hasWindowFocus() == true) {
            review.observedFocus = true
            return true
        }
        return (review.approvalChosen || review.dialog.isShowing && !review.observedFocus) &&
            SystemClock.uptimeMillis() < review.focusDeadline
    }

    fun cancel() { visible?.let { settle(it, FillChoice.DECLINE) } }
}
