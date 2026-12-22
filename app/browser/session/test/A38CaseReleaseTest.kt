package io.github.mymayankyadav.lemma.browser.drive

import io.github.mymayankyadav.lemma.browser.securefill.DriveOwnerApproval
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.tabs.DriveOpenSource
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.agent.tabs.DriveTabs
import org.lemma.browser.shell.companion.drive.*

/** The two per-use prompts are exercised on the registered device runner. Here we control
 * callback timing, including a status transition while a prompt is still outstanding. */
object A38CaseReleaseTest {
    @JvmStatic fun main(args: Array<String>) {
        val task = DriveTaskRef("study_01234")
        val session = UUID.randomUUID()
        val site = "https://admissions.example.org"
        val canonical = "case_123456"
        val expires = Instant.now().plusSeconds(300)
        val firstDigest = "1".repeat(64)
        val secondDigest = "2".repeat(64)
        val candidate = "security_123"
        val answerTo = UUID.randomUUID().toString()
        fun row(ref: String, digest: String) = JSONObject().put("ref", ref).put("revision", 1)
            .put("digest", digest).put("expires_at", expires.toString())
        val request = row("request_123", "b".repeat(64)).put("state", "waiting").put("review", "held")
            .put("task", task.value).put("transient", true).put("effect", "save").put("tier", "screen_lock")
            .put("consequence", "Save draft").put("binding", JSONObject().put("generation", 1)
                .put("tab_ref","t1").put("profile", "private").put("tab_version", 1)
                .put("site", site).put("field", "page").put("frame", "top").put("recipient", site))
        val preview = JSONObject().put("goal", "application").put("operation", "save")
            .put("observations", JSONArray().put("private_transfer")).put("target_relation", "unknown")
        val detail = row(canonical, firstDigest).put("preview", preview).put("state", "preview")
        val appointment = row("nomination_123", "c".repeat(64)).put("provider", "Synthetic")
            .put("state", "confirmed").put("candidate", candidate).put("purpose", "Review").put("case", detail)
        val status = JSONObject().put("task", task.value).put("generation", 0)
            .put("participants", JSONArray().put(row(candidate, "d".repeat(64))
                .put("role", "security").put("state", "active").put("display_name", "Security")))
            .put("requests", JSONArray())
        val historical = JSONObject().put("task", task.value).put("sequence", 1).put("from", candidate)
            .put("transient", true).put("profile", "private").put("tab_ref", "t1").put("expires", expires.toString())
            .put("body", JSONObject().put("kind", "assessment").put("assessment", "concern")
                .put("case_ref", canonical).put("revision", 1))
        var answers = 0
        var failEvents = false
        val channel = DriveTaskChannel { op, _, args ->
            when (op) {
                "create" -> JSONObject().put("ref", task.value)
                "events" -> {
                    if (failEvents) throw java.io.IOException("Synthetic feed failure")
                    if (args.getLong("after") == 0L && status.has("security")) JSONArray().put(historical) else JSONArray()
                }
                "status" -> status
                "session_start" -> status.put("generation", 1).put("state", "active")
                    .put("browser_session_ref", session.toString())
                "session_end" -> status.put("generation", 2).put("state", "paused")
                    .put("browser_session_ref", JSONObject.NULL).put("security", JSONObject.NULL)
                "tab" -> true
                "say" -> {
                    check(args.getString("answer_to") == answerTo && args.getString("text") == "Yes")
                    check(args.getJSONArray("to").length() == 0)
                    answers++
                    detail.put("state", "preview").put("digest", secondDigest)
                    preview.put("target_relation", "expected_site")
                    true
                }
                else -> error("Unexpected operation")
            }
        }
        val direct = Executor(Runnable::run)
        lateinit var host: AndroidDriveTaskHost
        lateinit var finish: () -> Unit
        val sent = mutableListOf<Int>()
        var prompts = 0
        val decisions = DriveDecisions(direct, direct, { true }, { domain, ref -> host.presented(domain, ref) },
            { host.recheck(it) }, { card, action, valid, done ->
                check(action == "release" && valid() && card.ref == canonical)
                val exact = DriveOwnerApproval.statement(card, action, UUID.randomUUID(), UUID.randomUUID(),
                    "synthetic", UUID.randomUUID(), expires.toEpochMilli())
                check(!exact.contains(card.displayedRef) && card.displayedRef != canonical)
                prompts++
                finish = { done(JSONObject(exact)) }
            }, { exact, valid ->
                check(valid() && exact.getString("domain") == CASE_RELEASE && exact.getString("ref") == canonical)
                check(exact.getString("digest") == detail.getString("digest"))
                sent.add(exact.getInt("revision"))
                true
            }, { host.refresh() })
        val published = mutableListOf<DriveTaskSnapshot?>()
        var defer = false
        val pending = ArrayDeque<Runnable>()
        val worker = Executor { if (defer) pending.add(it) else it.run() }
        host = AndroidDriveTaskHost(channel, worker, direct, { _, _, _ -> null }, decisions, {}, { published.add(it) })
        host.createTask(DriveTaskDraft("Study", "Save draft")) { check(it == task) }
        val binding = checkNotNull(host.session(session))
        binding.activate()
        val tab = DriveTabBinding("t1", 1, DriveTabProfile.PRIVATE)
        var nativeCurrent = true
        host.nativeCurrent = { id, live -> nativeCurrent && id == session && live.site == site && live.ref == tab.tabRef }
        binding.observe(tab, site, listOf(tab))
        status.put("requests", JSONArray().put(request)).put("security_request", request).put("security", appointment)
        host.refresh()
        fun cases() = host.snapshot()?.events?.filterIsInstance<DriveTaskEvent.SecurityCase>().orEmpty()
        fun handle() = cases().single().preview.ref
        val replies = mutableListOf<DecisionOutcome>()
        fun release(ref: CaseRef) = host.releaseCase(ref, replies::add)
        check(host.snapshot()!!.events.none { it is DriveTaskEvent.Decision })
        val old = handle()
        check(old.value != canonical)
        host.refresh()
        check(handle() == old)
        release(CaseRef(canonical))
        check(replies.last() == DecisionOutcome.CHANGED && prompts == 0)
        release(old)
        release(old)
        check(prompts == 1 && replies.last() == DecisionOutcome.REFUSED)
        finish()
        val late = finish
        check(sent == listOf(1) && replies.last() == DecisionOutcome.ACCEPTED)
        val signedPreview = checkNotNull(host.presented(CASE_RELEASE, old.value))
        detail.put("state", "released")
        check(!host.recheck(signedPreview))
        check(host.presented(CASE_RELEASE, old.value) == null)
        detail.put("state", "preview")
        host.refresh()
        check(cases().isEmpty())
        detail.put("state", "released")
        host.refresh()
        check(cases().isEmpty())
        detail.put("state", "preview")
        host.refresh()
        check(cases().isEmpty())
        detail.put("state", "clarification").put("revision", 2).put("digest", "a".repeat(64))
            .put("answer_to", answerTo).put("question", "Is this the intended destination?")
        host.refresh()
        val events = checkNotNull(host.snapshot()).events
        val question = events.filterIsInstance<DriveTaskEvent.Question>().single()
        val security = events.filterIsInstance<DriveTaskEvent.SecurityStatus>().single()
        check(question.clarification && question.securityNomination == security.appointment!!.ref)
        check(security.participant!!.live(Instant.now()) && security.participant!!.ref == question.from)
        val thread = checkNotNull(host.snapshot())
        checkNotNull(RolePicker.questionRoute(question, thread,
            DriveTaskState().also { it.update(thread, Instant.now()) }, Instant.now())) { "Security question is not in the thread" }
        check(cases().isEmpty())
        val held = request.getJSONObject("binding")
        for (field in listOf("generation", "tab_version")) {
            for (invalid in listOf(JSONObject.NULL, 2)) {
                held.put(field, invalid)
                host.refresh()
                check(host.snapshot()?.events?.none { it is DriveTaskEvent.Question } != false)
                host.send(task, "Yes", emptyList(), question.ref)
                check(answers == 0)
            }
            held.put(field, 1)
        }
        host.refresh()
        check(host.snapshot()!!.events.contains(question))
        defer = true
        host.send(task, "Yes", emptyList(), question.ref)
        defer = false
        nativeCurrent = false
        pending.removeFirst().run()
        check(answers == 0) { "A queued clarification must still match the native document" }
        nativeCurrent = true
        host.send(task, "Yes", emptyList(), question.ref)
        check(answers == 1)
        val next = handle()
        check(next != old && next.value != canonical)
        check(host.snapshot()!!.events.filterIsInstance<DriveTaskEvent.Assessment>().none { it.caseRef != null })
        host.refresh()
        check(handle() == next)
        release(old)
        host.handleCaseMyself(old)
        late()
        check(replies.last() == DecisionOutcome.CHANGED && prompts == 1 && sent == listOf(1))
        for ((revision, digest) in listOf(1 to firstDigest, 2 to "f".repeat(64))) {
            detail.put("revision", revision).put("digest", digest)
            host.refresh()
            check(cases().isEmpty())
            release(next)
            check(prompts == 1)
            detail.put("revision", 2).put("digest", secondDigest)
            host.refresh()
            check(handle() == next)
        }
        status.put("generation", 0)
        host.refresh()
        check(cases().isEmpty())
        status.put("generation", 1)
        host.refresh()
        release(next)
        finish()
        finish()
        release(next)
        check(sent == listOf(1, 2) && prompts == 2 && replies.last() == DecisionOutcome.REFUSED)
        // A terminal status is authoritative even when events on the same poll fail.
        // A delayed preview after that failure must not resurrect its old handle.
        status.put("security", JSONObject.NULL)
        failEvents = true
        host.refresh()
        check(host.snapshot() == null)
        failEvents = false
        status.put("security", appointment)
        host.refresh()
        check(cases().isEmpty() && host.presented(CASE_RELEASE, next.value) == null)
        release(next)
        check(prompts == 2 && replies.last() == DecisionOutcome.CHANGED)
        status.put("security", JSONObject.NULL)
        host.refresh()
        request.put("review", "satisfied")
        host.refresh()
        val decision = host.snapshot()!!.events.filterIsInstance<DriveTaskEvent.Decision>().single()
        check(decision.request.state == DecisionState.WAITING)
        val earlier = JSONObject(request.toString()).put("ref", "other_1234").put("state", "denied")
        status.put("requests", JSONArray().put(earlier).put(request))
        host.refresh()
        check(decision in host.snapshot()!!.events)
        request.put("review", "held")
        status.put("security", appointment)
        host.refresh()
        check(cases().isEmpty())
        // A new appointment can precede its first case. Even if its feed
        // fails, a delayed preview from an earlier appointment is stale.
        fun nomination(epoch: Int) = JSONObject(appointment.toString())
            .put("ref", "nomination_$epoch").put("epoch", epoch).put("revision", epoch)
        val reserved = nomination(3).put("state", "reserved").also { it.remove("case") }
        failEvents = true
        status.put("security", reserved)
        host.refresh()
        check(host.snapshot() == null)
        failEvents = false
        status.put("security", nomination(2))
        host.refresh()
        check(cases().isEmpty())
        status.put("security", reserved)
        host.refresh()
        check(host.snapshot()!!.events.filterIsInstance<DriveTaskEvent.SecurityStatus>().single().appointment!!.waiting)
        val current = nomination(3)
        current.getJSONObject("case").put("ref", "case_new_123").put("revision", 1)
        status.put("security", current)
        host.refresh()
        val third = handle()
        check(third != old && third != next)
        status.put("security", reserved)
        host.refresh()
        check(cases().isEmpty())
        status.put("security", current)
        host.refresh()
        check(handle() == third)
        release(next)
        check(prompts == 2 && replies.last() == DecisionOutcome.CHANGED)
        current.getJSONObject("case").put("state", "clarification").put("revision", 2)
            .put("answer_to", answerTo).put("question", "Is this the intended destination?")
        host.refresh()
        check(host.snapshot()!!.events.any { it is DriveTaskEvent.Question && it.clarification })
        val replacement = tab.copy(tabVersion = 2)
        published.clear()
        binding.observe(replacement, site, listOf(replacement))
        check(published.size >= 2 && published.all { snapshot ->
            snapshot?.events?.none { it is DriveTaskEvent.Question || it is DriveTaskEvent.SecurityStatus ||
                it is DriveTaskEvent.SecurityCase } == true
        })
        host.send(task, "Yes", emptyList(), answerTo)
        check(answers == 1)

        // Use the Kit's registry. Selecting the child increments both versions;
        // its opener stays live but is no longer the document we can act on.
        val tabs = DriveTabs()
        checkNotNull(tabs.open("t1", DriveOpenSource.STANDALONE, null, null))
        check(tabs.select("t1") && tabs.binding() == replacement)
        val fourth = nomination(4)
        fourth.getJSONObject("case").put("ref", "case_child_123").put("revision", 1)
        request.getJSONObject("binding").put("tab_version", replacement.tabVersion)
        status.put("security", fourth)
        host.refresh()
        val beforeChild = handle()
        check(host.presented(CASE_RELEASE, beforeChild.value) != null)
        checkNotNull(tabs.open("t2", DriveOpenSource.LINK, replacement.tabRef, replacement.tabVersion))
        fun observeSelection(ref: String, origin: String) {
            check(tabs.select(ref))
            val selected = checkNotNull(tabs.binding())
            val live = listOf("t1", "t2").map { checkNotNull(tabs.identity(it)).binding }
            binding.observe(selected, origin, live)
            val displayed = checkNotNull(host.snapshot()).liveTabs
            check(displayed.size == 2) { "Selecting a child must retain both live tab identities" }
            val background = displayed.first()
            val otherTab = live.single { it != selected }
            check(background.ref == otherTab.tabRef && background.version.toLong() == otherTab.tabVersion &&
                background.profile.wire == otherTab.profile.wireName)
            check(background.site.isEmpty() && background.field == null && background.fileVersions.isEmpty())
            host.grantSite(ParticipantRef("main_12345"), background) { check(it == DecisionOutcome.CHANGED) }
            check(displayed.last().let { it.ref == ref && it.version.toLong() == selected.tabVersion &&
                it.site == origin && it.field == "page" })
            check(cases().isEmpty() && binding.current())
            for (stale in listOf(old, next, third, beforeChild)) {
                check(host.presented(CASE_RELEASE, stale.value) == null)
                release(stale)
                check(prompts == 2 && replies.last() == DecisionOutcome.CHANGED)
            }
        }
        observeSelection("t2", "https://courses.example.org")
        observeSelection("t1", site)
        tabs.retire("t2")
        val focused = checkNotNull(tabs.binding())
        binding.observe(focused, site, listOf(focused))
        check(host.snapshot()!!.liveTabs.single().ref == "t1" && cases().isEmpty())
        binding.observe(focused, site, listOf(replacement))
        check(host.snapshot()!!.liveTabs.isEmpty())
        binding.retire()
        release(next)
        check(prompts == 2)
        decisions.close()
        host.close()
        println("A38_CASE_RELEASE_PASS")
    }
}
