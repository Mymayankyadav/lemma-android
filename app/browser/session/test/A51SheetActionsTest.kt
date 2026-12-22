package org.lemma.browser.shell.companion.drive

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import java.lang.reflect.Proxy
import java.time.Instant
import org.lemma.browser.shell.companion.DriveTaskHeaderState
import org.lemma.browser.shell.profiles.TabProfileKind

/** The Kit's own Security and Participants sheets: one tap closes the sheet and starts its action once. */
object A51SheetActionsTest {
    private val end: Instant = Instant.now().plusSeconds(600)
    private val task = DriveTaskRef("task")
    private val case = CaseRef("case")

    @JvmStatic fun main(arguments: Array<String>) {
        listOf(
            "Keep review on this device starts the host's action" to ::keepReview,
            "without such an action the owner reviews the case" to ::keepReviewWithoutAnAction,
            "Send this case starts once" to ::send,
            "a case that is no longer current starts nothing" to ::staleCase,
            "Revoke starts once" to ::revoke,
            "a participant who left starts nothing" to ::leftParticipant,
        ).forEach { (name, case) ->
            Dialog.browserFocused = true
            try { case() } catch (failure: Throwable) { throw AssertionError("$name: ${failure.message}", failure) }
        }
        println("A51_SHEET_ACTIONS_PASS")
    }

    private class Security(keep: Boolean = true) {
        val started = mutableListOf<String>()
        private val event = DriveTaskEvent.SecurityCase(
            DriveEventScope(task, 1, true, "t1", TabProfileKind.PRIVATE, "session", end, 7, 1),
            SecurityCasePreview(case, SecurityGoal.entries.first(), SecurityOperation.entries.first(), emptyList(),
                SecurityDestination.entries.first(), end, true))
        var live = DriveTaskSnapshot(task, "Application", DriveTaskHeaderState.Planning, sessionRef = "session", generation = 7,
            liveTabs = listOf(DriveLiveTab("t1", TabProfileKind.PRIVATE, 1, "https://example.invalid")), events = listOf(event))
        private val host = Proxy.newProxyInstance(DriveTaskHost::class.java.classLoader, arrayOf(DriveTaskHost::class.java)) { _, method, values ->
            start("${method.name.substringBefore('-')} ${(values.first() as? CaseRef)?.value ?: values.first()}")
            null
        } as DriveTaskHost
        val thread = SecuritySheetThread(Activity(), DriveTaskCompanionHost(host, { live }, {}, {}, {}, enabled = true,
            keepReviewOnDevice = if (keep) ({ start("keep ${it.value}") }) else null), { Dialog.browserFocused }, task, "session")
        val sheet: Dialog = thread.open()

        private fun start(action: String) {
            check(!sheet.isShowing) { "$action started under its sheet" }
            started += action
        }
        fun button(label: String): Button = button(sheet, label)
    }

    private fun button(sheet: Dialog, label: String) =
        checkNotNull((sheet.window?.decorView as LinearLayout).buttons().singleOrNull { it.text == label }) { "No $label button" }

    private fun Security.pressTwice(label: String, expected: String) {
        val button = button(label)
        // The second tap was queued before the first one closed the sheet.
        repeat(2) { button.press() }
        check(started == listOf(expected)) { "Started $started" }
        check(!sheet.isShowing)
    }

    private fun keepReview() = Security().pressTwice("Keep review on this device", "keep case")

    private fun keepReviewWithoutAnAction() = Security(keep = false).pressTwice("Keep review on this device", "handleCaseMyself case")

    private fun send() = Security().pressTwice("Send this case", "releaseCase case")

    private fun staleCase() {
        val security = Security()
        val buttons = listOf("Keep review on this device", "Send this case", "I'll review").map(security::button)
        security.live = security.live.copy(events = emptyList())
        buttons.forEach { it.press() }
        check(security.started.isEmpty() && security.sheet.isShowing) { "Started ${security.started}" }
    }

    private val worker = DriveParticipant(ParticipantRef("worker"), "Ari", ParticipantRole.WORKER, listOf("File"), end)
    private val security = DriveParticipant(ParticipantRef("security"), "Sam", ParticipantRole.SECURITY, listOf("Cases"), end)

    private fun revoke() {
        val started = mutableListOf<String>()
        lateinit var sheet: Dialog
        fun action(name: String): (ParticipantRef) -> Unit = {
            check(!sheet.isShowing) { "$name started under its sheet" }
            started += "$name ${it.value}"
        }
        sheet = ParticipantsSheet.show(Activity(), listOf(security), Instant::now, { true }, action("revoke"), action("replace"))
        val (revoke, replace) = listOf("Revoke", "Replace").map { button(sheet, it) }
        repeat(2) { revoke.press() }
        replace.press()
        check(started == listOf("revoke security")) { "Started $started" }
    }

    private fun leftParticipant() {
        var present = true
        val started = mutableListOf<ParticipantRef>()
        val sheet = ParticipantsSheet.show(Activity(), listOf(worker), Instant::now, { present }, { started += it }, null)
        present = false
        button(sheet, "Revoke").press()
        check(started.isEmpty() && sheet.isShowing) { "Started $started" }
    }
}
