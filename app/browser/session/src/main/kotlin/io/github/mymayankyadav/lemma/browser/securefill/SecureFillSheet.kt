package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** Presents only the site's origin and the masked information supplied by the Kit. */
internal class SecureFillSheet(private val activity: Activity) {
    enum class Choice { APPROVE, DECLINE, YOUR_TURN }

    private class Review(val dialog: AlertDialog) {
        val reply = CompletableFuture<Choice>()
        var approvalChosen = false
        var focusDeadline = SystemClock.uptimeMillis() + 400
        var observedFocus = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var visible: Review? = null

    fun show(
        site: String,
        task: String,
        code: Boolean,
        sender: String?,
        expiresAtMillis: Long?,
        maskedCode: String?,
        finished: CompletionStage<Unit>,
        current: () -> Boolean,
    ): CompletionStage<Choice> {
        if (visible != null || !current() || !activity.hasWindowFocus() || finished.toCompletableFuture().isDone) {
            return CompletableFuture.completedFuture(Choice.YOUR_TURN)
        }
        if (code && (sender == null || expiresAtMillis == null || maskedCode != "••••")) {
            return CompletableFuture.completedFuture(Choice.DECLINE)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (code) "Fill one-time code" else "Fill saved password")
            .setMessage(site)
            .setPositiveButton("Approve with passkey", null)
            .setNeutralButton("I’ll do it myself", null)
            .setNegativeButton("Don’t", null)
            .create()
        val review = Review(dialog)
        visible = review
        dialog.setOnDismissListener {
            if (!review.approvalChosen) settle(review, Choice.DECLINE)
        }
        finished.whenComplete { _, _ ->
            if (Looper.myLooper() == Looper.getMainLooper()) settle(review, Choice.DECLINE)
            else main.post { settle(review, Choice.DECLINE) }
        }
        if (visible !== review) return review.reply
        try {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            val shown = SystemClock.uptimeMillis()
            val timeout = shown + 120_000
            val choices = mapOf(AlertDialog.BUTTON_POSITIVE to Choice.APPROVE, AlertDialog.BUTTON_NEUTRAL to Choice.YOUR_TURN,
                AlertDialog.BUTTON_NEGATIVE to Choice.DECLINE)
            val buttons = choices.mapKeys { (id, _) -> dialog.getButton(id) }
            for ((button, choice) in buttons) {
                button.isEnabled = false
                button.filterTouchesWhenObscured = true
                button.setOnClickListener {
                    val now = SystemClock.uptimeMillis()
                    val focused = dialog.window?.decorView?.hasWindowFocus() == true
                    if (visible === review && focused && current() && now in (shown + 400) until timeout &&
                        (expiresAtMillis == null || System.currentTimeMillis() < expiresAtMillis)) {
                        if (choice == Choice.APPROVE) {
                            review.approvalChosen = true
                            review.focusDeadline = now + 1_000
                            dialog.dismiss()
                            afterDismissal(review, current, minOf(timeout, now + 1_000))
                        } else settle(review, choice)
                    }
                }
            }
            fun tick() {
                if (visible !== review || review.approvalChosen) return
                val now = SystemClock.uptimeMillis()
                val codeLeft = expiresAtMillis?.minus(System.currentTimeMillis())
                if (!current() || now >= timeout || codeLeft != null && codeLeft <= 0) {
                    settle(review, Choice.DECLINE)
                    return
                }
                dialog.setMessage(buildString {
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
            settle(review, Choice.DECLINE)
        }
        return review.reply
    }

    private fun afterDismissal(review: Review, current: () -> Boolean, deadline: Long) {
        if (visible !== review) return
        val now = SystemClock.uptimeMillis()
        if (!current() || now >= deadline) settle(review, Choice.DECLINE)
        else if (activity.hasWindowFocus()) settle(review, Choice.APPROVE)
        else main.postAtTime({ afterDismissal(review, current, deadline) }, review, now + 20)
    }

    private fun settle(review: Review, choice: Choice) {
        if (visible !== review) return
        visible = null
        main.removeCallbacksAndMessages(review)
        runCatching { review.dialog.dismiss() }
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

    fun cancel() { visible?.let { settle(it, Choice.DECLINE) } }
}
