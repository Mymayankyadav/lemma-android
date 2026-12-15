package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.features.DriveInboxRoute
import java.time.Instant
import java.util.UUID
import org.lemma.browser.shell.companion.DriveTaskHeaderState
import org.lemma.browser.shell.companion.drive.*
import org.lemma.browser.shell.profiles.TabProfileKind

object A38InboxRouteTest {
    @JvmStatic fun main(args: Array<String>) {
        val now = Instant.now()
        val task = DriveTaskRef("task_1234")
        val session = UUID.randomUUID().toString()
        val site = "https://admissions.example.org"
        val profile = TabProfileKind.PRIVATE
        val scope = DriveEventScope(task, 1, true, "t1", profile, session)
        val request = DecisionRequest(task, DecisionRef("request_1234"), 9, "1".repeat(64), DecisionTier.SCREEN_LOCK,
            "Send", "t1", profile, 1, site, "e45", "Notes.pdf", 3, null, now.plusSeconds(45),
            "Share with the university", true, fileRef = "file_1234", sessionRef = session)
        val tab = DriveLiveTab("t1", profile, 1, site, "e45", mapOf("file_1234" to 3))
        val decision = DriveTaskEvent.Decision(scope, request)
        val live = DriveTaskSnapshot(task, "University", DriveTaskHeaderState.PausedDecisions(1), sessionRef = session,
            liveTabs = listOf(tab), events = listOf(decision))
        val url = "lemma://drive-request/task_1234/request_1234/9/" + request.digest
        val route = checkNotNull(DriveInboxRoute.parse(url))
        check(route.resolve(live, now) === decision.request)
        check(route.resolve(live, request.endsAt) == null && route.resolve(null, now) == null)
        check(route.copy(digest = "2".repeat(64)).resolve(live, now) == null)
        check(route.resolve(live.copy(liveTabs = emptyList()), now) == null)
        check(route.resolve(live.copy(liveTabs = listOf(tab.copy(fileVersions = mapOf("file_1234" to 4)))), now) == null)
        val newer = decision.copy(request = request.copy(revision = 10))
        check(route.resolve(live.copy(events = listOf(decision, newer)), now) == null)
        val receipt = DriveTaskEvent.Receipt(scope.copy(sequence = 2), request.ref, 9, request.digest,
            ReceiptState.CONFIRMED, request.file, request.fileVersion, site, "claim_123")
        check(route.resolve(live.copy(events = listOf(decision, receipt)), now) == null)
        check(DecisionBinding.presentation(request, live, null, true, now) == DecisionPresentation.AWAITING_RECEIPT)
        check(DecisionBinding.presentation(request, live, receipt, true, now) == DecisionPresentation.CONFIRMED)
        for (invalid in listOf(url + "?action=approve", url + "#deny", url.replace("/9/", "/0/"),
            url.replace("task_", "task%5f"), url.replace("/9/", "/9999999999/"))) {
            check(DriveInboxRoute.parse(invalid) == null)
        }
        println("A38_INBOX_ROUTE_PASS")
    }
}
