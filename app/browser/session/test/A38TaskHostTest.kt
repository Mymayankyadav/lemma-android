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
        // The panel accepts only a snapshot of the live task's own generation.
        check(host.snapshot()?.generation == binding.generation.toLong())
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
        fun ask(sequence: Int, version: Int, profile: String = "private"): String {
            val questionId = UUID.randomUUID().toString()
            val body = JSONObject().put("kind", "question").put("id", questionId).put("question", "Which option?")
                .put("choices", JSONArray().put(JSONObject().put("label", "First"))).put("allow_text", false)
            conversation += JSONObject(ephemeral.toString()).put("sequence", sequence).put("from", participant.value)
                .put("transient", profile == "private").put("profile", profile).put("body", body)
                .put("generation", 1).put("tab_version", version)
            host.refresh()
            check(host.snapshot()!!.events.filterIsInstance<DriveTaskEvent.Question>().single().ref == questionId)
            return questionId
        }
        fun retired(ref: String) {
            check(host.snapshot()!!.events.none { it is DriveTaskEvent.Question })
            host.send(task, "First", listOf(participant), ref)
            check("say" !in operations)
        }
        val answered = ask(3, 10)
        conversation += JSONObject(ephemeral.toString()).put("sequence", 4).put("body",
            JSONObject().put("kind", "answer").put("answer_to", answered).put("text", "First"))
        host.refresh()
        retired(answered)
        val moved = ask(5, 10)
        val navigated = back.copy(tabVersion = 11)
        binding.observe(navigated, "https://one.example.org", listOf(navigated))
        retired(moved)
        val personal = other.copy(tabVersion = 12)
        binding.observe(personal, "https://one.example.org", listOf(personal))
        val closed = ask(6, 12, "personal")
        binding.unavailable()
        binding.observe(personal, "https://one.example.org", listOf(personal))
        retired(closed)
        binding.retire()
        check(!binding.current() && host.snapshot()?.liveTabs?.isEmpty() == true)
        check(operations.count { it == "session_end" } == 1)
        host.stop(task)
        check(operations.last() == "stop" && host.snapshot() == null)
        host.close()
        questionBindings()
        println("A38_TASK_HOST_PASS")
    }

    /** Core returns the original pair only on Owner question rows, outside the Companion payload. */
    private fun questionBindings() {
        val task = DriveTaskRef("study_01234")
        val author = ParticipantRef("worker_01234")
        val session = UUID.randomUUID()
        val expires = Instant.now().plusSeconds(120).toString()
        val status = JSONObject().put("task", task.value).put("generation", 0).put("state", "planning")
            .put("requests", JSONArray()).put("participants", JSONArray().put(JSONObject()
                .put("ref", author.value).put("role", "worker").put("display_name", "Worker")
                .put("state", "active").put("expires_at", expires)))
        val feed = mutableListOf<JSONObject>()
        val sent = mutableListOf<JSONObject>()
        val channel = DriveTaskChannel { op, _, args ->
            when (op) {
                "create" -> JSONObject().put("ref", task.value)
                "status" -> status
                "events" -> JSONArray(feed.filter { it.getLong("sequence") > args.getLong("after") })
                "tab" -> true
                "say" -> sent.add(args)
                "session_end" -> JSONObject().put("state", "paused").put("generation", 2)
                else -> error("Unexpected operation $op")
            }
        }
        val queued = ArrayDeque<Runnable>()
        var defer = false
        val host = AndroidDriveTaskHost(channel, Executor { if (defer) queued.add(it) else it.run() },
            Executor(Runnable::run), { _, _, _ -> null }, OwnerOperation { _, _, _, _, _ -> error("Approval") }, {}, {})
        host.createTask(DriveTaskDraft("Study", "Compare proposals")) { check(it == task) }
        val privateTab = DriveTabBinding("t1", 7, DriveTabProfile.PRIVATE)
        val selected = DriveTabBinding("t2", 11, DriveTabProfile.PERSONAL)
        var seatCurrent = true
        var reportedVersion = 11
        host.nativeCurrent = { id, tab -> id == session && tab.ref == "t2" && tab.version == reportedVersion && seatCurrent }
        fun ask(tab: DriveTabBinding?, generation: Any?, version: Any?): String {
            val id = UUID.randomUUID().toString()
            val body = JSONObject().put("kind", "question").put("id", id).put("question", "Which day?")
                .put("choices", JSONArray().put(JSONObject().put("label", "Monday"))).put("allow_text", false)
            feed += JSONObject().put("task", task.value).put("from", author.value).put("sequence", feed.size + 1)
                .put("body", body).put("expires", expires).put("transient", tab == privateTab)
                .put("profile", tab?.profile?.wireName).put("tab_ref", tab?.tabRef)
                .put("generation", generation).put("tab_version", version)
            host.refresh()
            return id
        }
        val failures = mutableListOf<String>()
        // The Kit's own check, as the thread runs it before it draws a question.
        fun route(question: DriveTaskEvent.Question, view: DriveTaskSnapshot): RolePicker.QuestionRoute? {
            val now = Instant.now()
            return RolePicker.questionRoute(question, view, DriveTaskState().also { it.update(view, now) }, now)
        }
        fun shown(id: String): Boolean {
            val view = checkNotNull(host.snapshot())
            return view.events.filterIsInstance<DriveTaskEvent.Question>().any { it.ref == id && route(it, view) != null }
        }
        fun expect(name: String, id: String, visible: Boolean, send: Boolean, tab: DriveTabBinding? = null,
                   whileQueued: () -> Unit = {}) {
            val questions = checkNotNull(host.snapshot()).events.filterIsInstance<DriveTaskEvent.Question>()
            if (questions.any { it.ref == id } != visible) failures += "$name card"
            if (shown(id) != visible) failures += "$name thread"
            val before = sent.size
            defer = true
            host.send(task, "Monday", listOf(author), id)
            defer = false
            whileQueued()
            while (queued.isNotEmpty()) queued.removeFirst().run()
            if (sent.size != before + (if (send) 1 else 0)) failures += "$name dispatch"
            else if (send) {
                val args = sent.last()
                check(args.getString("answer_to") == id && args.getString("text") == "Monday")
                check(args.getJSONArray("to").let { it.length() == 1 && it.getString(0) == author.value })
                if (tab == null) check(args.length() == 3)
                else check(args.length() == 6 && args.getString("tab_ref") == tab.tabRef &&
                    args.getString("profile") == tab.profile.wireName && args.getInt("generation") == 1)
            }
        }
        expect("legacy planning", ask(null, null, null), true, true)
        expect("planning", ask(null, JSONObject.NULL, JSONObject.NULL), true, true)
        val pending = ask(null, JSONObject.NULL, JSONObject.NULL)
        fun link() {
            status.put("state", "active").put("generation", 1).put("browser_session_ref", session.toString())
            host.refresh()
        }
        expect("link during queue", pending, true, false, whileQueued = ::link)
        expect("linked before adoption", pending, false, false)
        val binding = checkNotNull(host.session(session))
        binding.observe(selected, "https://one.example.org", listOf(privateTab, selected))
        expect("cached planning", pending, false, false)
        expect("active tabless", ask(null, JSONObject.NULL, JSONObject.NULL), false, false)
        for ((gen, version) in listOf(null to null, null to 11, 1 to null, JSONObject.NULL to 11,
            1 to JSONObject.NULL, 2 to 11, 1 to 10, 1 to "11", 1 to 11.5, 1 to 4294967307L)) {
            val stale = ask(selected, gen, version)
            host.refresh()
            expect("binding $gen/$version", stale, false, false)
        }
        expect("background stale", ask(privateTab, 1, 11), false, false)
        expect("background current", ask(privateTab, 1, 7), true, true, privateTab)
        expect("personal current", ask(selected, 1, 11), true, true, selected)
        val view = checkNotNull(host.snapshot())
        val open = view.events.filterIsInstance<DriveTaskEvent.Question>().last()
        check(route(open, view) != null)
        // A later generation or document of the same tab does not adopt the open question.
        val moved = view.liveTabs.map { if (it.ref == "t2") it.copy(version = 12) else it }
        if (route(open, view.copy(generation = 2)) != null) failures += "old generation thread"
        if (route(open, view.copy(liveTabs = moved)) != null) failures += "old document thread"
        expect("native change", ask(privateTab, 1, 7), true, false) { seatCurrent = false }
        seatCurrent = true
        expect("document change", ask(selected, 1, 11), true, false) {
            reportedVersion = 12
            val moved = selected.copy(tabVersion = 12)
            binding.observe(moved, "https://one.example.org", listOf(privateTab, moved))
        }
        expect("generation change", ask(selected, 1, 12), true, false) {
            status.put("generation", 2)
            host.refresh()
        }
        host.close()
        check(failures.isEmpty()) { failures.joinToString() }
    }
}
