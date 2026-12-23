package io.github.mymayankyadav.lemma.browser.securefill

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.os.Handler
import android.widget.LinearLayout
import java.util.concurrent.CompletableFuture
import org.lemma.browser.approvals.look.Action
import org.lemma.browser.approvals.look.Label
import org.lemma.browser.approvals.look.LineSheet
import org.lemma.browser.rules.Origin
import org.lemma.browser.securefill.FillChoice
import org.lemma.browser.securefill.FillKind
import org.lemma.browser.securefill.FillSheetRequest

private val site = checkNotNull(Origin.parse("https://campus.example"))
private val password = FillSheetRequest(site, FillKind.PASSWORD, null, null, null)

private class Case(line: Boolean, data: FillSheetRequest = password) {
    val activity = Activity(line)
    val finished = CompletableFuture<Unit>()
    var allowed = true
    val sheet = SecureFillSheet(activity, "Check enrolment") { from, _ -> from == site && allowed }
    val result = sheet.show(data, finished).toCompletableFuture()
    val current get() = checkNotNull(Dialog.last)
    val lineViews get() = ((current as LineSheet).content as LinearLayout).children
    val actions get() = if (activity.line) lineViews.filterIsInstance<Action>()
        else (1..3).map { (current as AlertDialog).getButton(it) }

    fun expect(value: FillChoice) {
        check(result.isDone && result.join() == value && Dialog.last == null)
    }
}

fun main() {
    for (line in listOf(false, true)) {
        val choices = listOf(FillChoice.APPROVE, FillChoice.YOUR_TURN, FillChoice.DECLINE)
        for ((index, pick) in choices.withIndex()) with(Case(line)) {
            check(sheet.trustedPromptHasFocus() && actions.size == 3)
            if (line) {
                check(lineViews.filterIsInstance<Label>().any { it.text == "Site " + site.value })
                check(actions.filterIsInstance<Action>().map { it.words } ==
                    listOf("Fill with passkey", "I’ll type it", "Not me"))
            }
            val key = actions[index]
            check(key.filterTouchesWhenObscured && !key.isEnabled)
            Handler.advance(399)
            key.directly()
            check(!result.isDone)
            Handler.advance(1)
            check(key.isEnabled)
            key.touch(obscured = true)
            check(!result.isDone)
            current.window!!.decorView.focused = false
            key.touch()
            check(!result.isDone)
            current.window!!.decorView.focused = true
            key.touch()
            if (pick == FillChoice.APPROVE) {
                check(!result.isDone && Dialog.last == null)
                activity.focus = true
                Handler.advance(30)
            }
            expect(pick)
        }
        with(Case(line)) {
            Handler.advance(120_000)
            expect(FillChoice.DECLINE)
        }
        with(Case(line)) {
            finished.complete(Unit)
            expect(FillChoice.DECLINE)
        }
        with(Case(line)) {
            Handler.advance(400)
            actions[0].touch()
            allowed = false
            activity.focus = true
            Handler.advance(20)
            expect(FillChoice.DECLINE)
        }
        with(Case(line)) {
            Handler.advance(400)
            actions[0].touch()
            Handler.advance(1_000)
            expect(FillChoice.DECLINE)
        }
        with(Case(line)) {
            sheet.cancel()
            expect(FillChoice.DECLINE)
        }
        val code = FillSheetRequest(site, FillKind.CODE, "School", System.currentTimeMillis() + 20_000, "••••")
        with(Case(line, code.copy(maskedCode = "invalid"))) { expect(FillChoice.DECLINE) }
        with(Case(line, code)) {
            val text = if (line) lineViews.filterIsInstance<Label>().joinToString { it.text }
                else (current as AlertDialog).messageText
            check("••••" in text && "School" in text)
            sheet.cancel()
            expect(FillChoice.DECLINE)
        }
    }
    with(Case(true)) {
        Handler.advance(400)
        (current as LineSheet).acceptingInput = false
        actions[0].touch()
        check(!result.isDone)
        current.dismiss()
        expect(FillChoice.DECLINE)
    }
    println("A61_SECURE_PROMPT_HOST_PASS")
}
