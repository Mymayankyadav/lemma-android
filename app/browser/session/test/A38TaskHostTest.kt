package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.gateway.CoreAccess
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.tabs.*
import org.lemma.browser.shell.companion.drive.*
import org.lemma.browser.shell.profiles.TabProfileKind

object A38TaskHostTest {
    @JvmStatic fun main(args: Array<String>) {
        val now = Instant.now()
        val expires = now.plusSeconds(120)
        val task = DriveTaskRef("task_12345")
        val session = UUID.randomUUID()
        val participant = ParticipantRef("main_12345")
        val operations = mutableListOf<String>()
        val status = JSONObject().put("task", task.value).put("state", "planning").put("generation", 0)
            .put("requests", JSONArray()).put("participants", JSONArray().put(JSONObject()
                .put("ref", participant.value).put("role", "main").put("display_name", "Main")
                .put("digest", "e".repeat(64)).put("revision", 1).put("state", "active")
                .put("expires_at", expires.toString())))
        val channel = DriveTaskChannel { op, ref, body ->
            operations += op
            if (op != "create") check(ref == task.value)
            when (op) {
                "create" -> {
                    check(ref == null && body.getString("goal") == "Find a course")
                    JSONObject().put("ref", task.value)
                }
                "status" -> status
                "events" -> JSONArray()
                "session_start", "session_end" -> {
                    check(body.getString("browser_session_ref") == session.toString())
                    val start = op == "session_start"
                    check(body.getInt("generation") == if (start) 0 else 1)
                    status.put("generation", if (start) 1 else 2).put("state", if (start) "active" else "paused")
                        .put("browser_session_ref", if (start) session.toString() else JSONObject.NULL)
                }
                "tab" -> {
                    check(body.getString("tab_ref") == "t1")
                    val observation = body.getJSONObject("snapshot")
                    check(observation.getString("site") == "https://one.example.org")
                    check(!observation.toString().contains("sensitive"))
                    check(!observation.has("policy_facts"))
                    true
                }
                "stop" -> true
                else -> error("Unexpected operation")
            }
        }
        val same = Executor { it.run() }
        val gate = OwnerOperationGate { now }
        val owner = object : OwnerOperation, GrantOperation {
            override fun submit(domain: String, ref: String, action: String, revision: Int?, done: (DecisionOutcome) -> Unit) =
                error("Unexpected decision")
            override fun grant(card: OwnerOperationCard, done: (DecisionOutcome) -> Unit) {
                val ticket = checkNotNull(gate.begin(card, "grant_scope"))
                check(gate.consume(ticket, card))
                done(DecisionOutcome.ACCEPTED)
            }
        }
        val host = AndroidDriveTaskHost(channel, same, same, { _, _, _ -> null }, owner, {}, {})
        host.createTask(DriveTaskDraft("Course", "Find a course")) { check(it == task) }
        check(host.snapshot()?.task == task && operations.none { it == "session_start" })
        val binding = checkNotNull(host.session(session))
        check(!binding.current())
        binding.activate()
        binding.activate()
        check(binding.current() && operations.count { it == "session_start" } == 1)
        val tab = DriveTabBinding("t1", 7, DriveTabProfile.PRIVATE)
        binding.observe(tab, "https://one.example.org:443/sensitive?a=b", listOf(tab))
        val live = checkNotNull(host.snapshot()).liveTabs.single()
        val card = checkNotNull(host.presented("drive-participant-v1", participant.value))
        val confirmed = checkNotNull(gate.begin(card, "confirm"))
        check(gate.consume(confirmed, card))
        host.grantSite(participant, live) { check(it == DecisionOutcome.ACCEPTED) }
        val scope = DriveGrants.site(session, live)
        check(JSONObject(scope).getString("resource_ref") == session.toString())
        check(!DriveGrants.live(scope, session, emptyList(), live.copy(site = "https://two.example.org"), now))
        check(!DriveGrants.live(scope, UUID.randomUUID(), emptyList(), live, now))
        check(gate.begin(card.copy(scope = scope), "grant_scope") == null)
        val original = StagedFile("course_pdf", "Notes.pdf", 1, 100, FileAccess.UPLOAD_ONLY, "You", expires)
        for (file in listOf(original, original.copy(version = 2))) {
            val grant = card.copy(scope = DriveGrants.file(file))
            check(JSONObject(grant.scope!!).getString("access") == "upload")
            val pending = checkNotNull(gate.begin(grant, "grant_scope"))
            check(gate.begin(grant, "grant_scope") == null && gate.consume(pending, grant))
            check(!DriveGrants.live(grant.scope, session, listOf(file.copy(version = 3)), live, now))
        }
        check(JSONObject(DriveGrants.file(original.copy(access = FileAccess.MAIN_CAN_READ))).getString("access") == "read")
        val url = CoreAccess.ORIGIN.toString() + "/functions/v1/push?driveWorkspaceUpload=version1." +
            now.plusSeconds(30).epochSecond + "." + "a".repeat(64)
        check(DriveStaging.deadline(URI(url), "version1", now) > now)
        for (bad in listOf(url.replace("https://", "http://"), url.replace("supabase.co", "example.org"),
            url + "&next=evil", url + "#fragment", url.replace("version1", "version2"))) {
            check(runCatching { DriveStaging.deadline(URI(bad), "version1", now) }.isFailure)
        }
        binding.retire()
        check(!binding.current() && host.snapshot()?.liveTabs?.isEmpty() == true)
        check(operations.count { it == "session_end" } == 1)
        host.stop(task)
        check(operations.last() == "stop" && host.snapshot() == null)
        host.close()
        println("A38_TASK_HOST_PASS")
    }
}
