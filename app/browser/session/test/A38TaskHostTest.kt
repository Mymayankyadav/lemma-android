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
        val ephemeral = JSONObject().put("task", task.value).put("sequence", 1).put("from", "owner")
            .put("profile", "private").put("tab_ref", "t1").put("transient", true)
            .put("expires", expires.toString()).put("body", JSONObject().put("kind", "message").put("text", "Private"))
        var privateRows = false
        val conversation = mutableListOf<JSONObject>()
        var closedTabs = 0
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
                "invite" -> {
                    check(body.length() == 4 && body.getString("role") == "main")
                    check(body.getJSONArray("inputs").length() == 0 && body.isNull("output") && body.isNull("reports_to"))
                    JSONObject().put("invitation", "join_one").put("expires_at", expires.toString())
                }
                "status" -> status
                "events" -> JSONArray().also { rows ->
                    if (privateRows && body.getLong("after") < ephemeral.getLong("sequence")) rows.put(ephemeral)
                    conversation.filter { it.getLong("sequence") > body.getLong("after") }.forEach { rows.put(it) }
                }
                "session_start", "session_end" -> {
                    check(body.getString("browser_session_ref") == session.toString())
                    val start = op == "session_start"
                    check(body.getInt("generation") == if (start) 0 else 1)
                    status.put("generation", if (start) 1 else 2).put("state", if (start) "active" else "paused")
                        .put("browser_session_ref", if (start) session.toString() else JSONObject.NULL)
                }
                "tab" -> {
                    check(body.getString("tab_ref") == "t1")
                    if (body.isNull("snapshot")) {
                        closedTabs++
                        return@DriveTaskChannel true
                    }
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
        host.inviteMain { check(it == null) }
        val slots = status.getJSONArray("participants")
        status.put("participants", JSONArray())
        host.refresh()
        host.inviteMain { check(it?.role == "Main" && it.prompt == "join_one") }
        status.put("participants", slots)
        slots.getJSONObject(0).put("state", "requested")
        host.refresh()
        host.inviteMain { check(it == null) }
        check(operations.count { it == "invite" } == 1)
        slots.getJSONObject(0).put("state", "active")
        host.refresh()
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
        val receipt = JSONObject().put("task", task.value).put("ref", "decision_123")
            .put("revision", 1).put("digest", "b".repeat(64)).put("expires_at", expires.toString())
            .put("review", "unneeded").put("state", "done").put("tier", "screen_lock")
            .put("effect", "save").put("consequence", "Save").put("transient", true)
            .put("binding", JSONObject().put("generation", 1).put("tab_ref", "t1").put("profile", "private")
                .put("tab_version", 7).put("site", live.site).put("field", "page"))
            .put("receipt", JSONObject().put("outcome", "confirmed").put("claim", UUID.randomUUID().toString()))
        status.put("requests", JSONArray().put(receipt))
        host.refresh()
        val privateReceipt = host.snapshot()!!.events.filterIsInstance<DriveTaskEvent.Receipt>().single()
        check(privateReceipt.transient && privateReceipt.state == ReceiptState.CONFIRMED)
        status.put("requests", JSONArray())
        privateRows = true
        host.refresh()
        check(host.snapshot()!!.events.single().transient)
        val next = tab.copy(tabVersion = 8)
        binding.observe(next, "https://one.example.org", listOf(next))
        check(host.snapshot()!!.events.single().transient)
        privateRows = false
        val other = DriveTabBinding("t1", 9, DriveTabProfile.PERSONAL)
        binding.observe(other, "https://one.example.org", listOf(other))
        check(host.snapshot()!!.events.isEmpty())
        val back = tab.copy(tabVersion = 10)
        binding.observe(back, "https://one.example.org", listOf(back))
        check(host.snapshot()!!.events.isEmpty())
        ephemeral.put("sequence", 2)
        privateRows = true
        host.refresh()
        check(host.snapshot()!!.events.single().transient)
        privateRows = false
        binding.unavailable()
        check(closedTabs == 1 && host.snapshot()!!.liveTabs.isEmpty() && host.snapshot()!!.events.isEmpty())
        binding.observe(back, "https://one.example.org", listOf(back))
        check(host.snapshot()!!.events.isEmpty())
        fun ask(sequence: Int, profile: String = "private"): String {
            val questionId = UUID.randomUUID().toString()
            val body = JSONObject().put("kind", "question").put("id", questionId).put("question", "Which option?")
                .put("choices", JSONArray().put(JSONObject().put("label", "First"))).put("allow_text", false)
            conversation += JSONObject(ephemeral.toString()).put("sequence", sequence).put("from", participant.value)
                .put("transient", profile == "private").put("profile", profile).put("body", body)
            host.refresh()
            check(host.snapshot()!!.events.filterIsInstance<DriveTaskEvent.Question>().single().ref == questionId)
            return questionId
        }
        fun retired(ref: String) {
            check(host.snapshot()!!.events.none { it is DriveTaskEvent.Question })
            host.send(task, "First", listOf(participant), ref)
            check("say" !in operations)
        }
        val answered = ask(3)
        conversation += JSONObject(ephemeral.toString()).put("sequence", 4).put("body",
            JSONObject().put("kind", "answer").put("answer_to", answered).put("text", "First"))
        host.refresh()
        retired(answered)
        val moved = ask(5)
        val navigated = back.copy(tabVersion = 11)
        binding.observe(navigated, "https://one.example.org", listOf(navigated))
        retired(moved)
        val personal = other.copy(tabVersion = 12)
        binding.observe(personal, "https://one.example.org", listOf(personal))
        val closed = ask(6, "personal")
        binding.unavailable()
        binding.observe(personal, "https://one.example.org", listOf(personal))
        retired(closed)
        binding.retire()
        check(!binding.current() && host.snapshot()?.liveTabs?.isEmpty() == true)
        check(operations.count { it == "session_end" } == 1)
        host.stop(task)
        check(operations.last() == "stop" && host.snapshot() == null)
        host.close()
        println("A38_TASK_HOST_PASS")
    }
}
