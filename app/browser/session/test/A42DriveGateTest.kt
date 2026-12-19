package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.time.Instant
import org.lemma.browser.shell.companion.DriveTaskHeaderState
import org.lemma.browser.shell.companion.drive.*
import org.lemma.browser.shell.profiles.TabProfileKind

object A42DriveGateTest {
    @JvmStatic fun main(args: Array<String>) {
        val task = DriveTaskRef("task-1234")
        val binding = WorkflowBinding("owner", "device", task.value, "session", "binding-1",
            3, "tab-1", "personal", 7, 200_000, "inputs-01", "e".repeat(64))
        val profile = TabProfileKind.PERSONAL
        val scope = DriveEventScope(task, 1, false, binding.tab, profile, binding.session)
        val site = "https://fixture.invalid"
        val tab = DriveLiveTab(binding.tab, profile, 7, site, fileVersions = mapOf("file-1" to 4))
        val waiting = DecisionRequest(task, DecisionRef("decision-1234"), 2, "a".repeat(64),
            DecisionTier.SCREEN_LOCK, "Save", binding.tab, profile, 7, site, null, "Notes", 4, null,
            Instant.ofEpochMilli(60_000), "Save to workspace", false, DecisionEffect.SAVE,
            fileRef = "file-1", sessionRef = binding.session)
        val event = DriveTaskEvent.Decision(scope, waiting)
        val view = DriveTaskSnapshot(task, "Task", DriveTaskHeaderState.PausedDecisions(1),
            sessionRef = binding.session, liveTabs = listOf(tab), events = listOf(event), generation = 3)
        val revision = DriveRevision("stage-1", null, "workspace", 4, waiting.ref.value, 2, waiting.digest)
        fun resolves(snapshot: DriveTaskSnapshot = view, pin: DriveRevision = revision, stage: String = "stage-1",
                     decision: String? = null, now: Long = 10) =
            pin.resolve(snapshot, binding, stage, decision, "workspace", 4, Instant.ofEpochMilli(now))
        check(resolves() === waiting)
        check(resolves(view.copy(generation = 9)) == null)
        check(resolves(view.copy(sessionRef = "other")) == null)
        check(resolves(view.copy(liveTabs = listOf(tab, tab))) == null)
        check(resolves(view.copy(liveTabs = listOf(tab.copy(profile = TabProfileKind.PRIVATE)))) == null)
        check(resolves(view.copy(liveTabs = listOf(tab.copy(version = 8)))) == null)
        check(resolves(view.copy(liveTabs = listOf(tab.copy(fileVersions = mapOf("file-1" to 5))))) == null)
        check(resolves(pin = revision.copy(digest = "b".repeat(64))) == null)
        check(resolves(pin = revision.copy(alias = "elsewhere")) == null)
        check(resolves(pin = revision.copy(expectedVersion = 5)) == null)
        check(resolves(stage = "other") == null && resolves(now = 60_000) == null)
        val approved = waiting.copy(state = DecisionState.APPROVED)
        val approval = revision.copy(decisionRef = "signed-1")
        val approvedView = view.copy(events = listOf(event.copy(request = approved)))
        check(resolves(approvedView) == null && resolves(view, approval, decision = "signed-1") == null)
        check(resolves(approvedView, approval, decision = "signed-1") === approved)
        check(resolves(approvedView, approval, decision = "signed-2") == null)
        val replaced = approvedView.copy(events = approvedView.events + event.copy(request = waiting.copy(revision = 3)))
        check(resolves(replaced, approval, decision = "signed-1") == null)
        val receipt = DriveTaskEvent.Receipt(scope.copy(sequence = 2), waiting.ref, 2, waiting.digest,
            ReceiptState.UNCERTAIN, waiting.file, 4, site, "claim-1234")
        check(resolves(approvedView.copy(events = approvedView.events + receipt), approval, decision = "signed-1") == null)
        for (state in DecisionState.entries - DecisionState.APPROVED) {
            val changed = view.copy(events = listOf(event.copy(request = waiting.copy(state = state))))
            check(resolves(changed, approval, decision = "signed-1") == null)
        }
        println("A42 native Drive binding, supersession, denial and receipt checks passed")
    }
}
