package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.drive.*
import io.github.mymayankyadav.lemma.browser.securefill.BrowserActReceipt
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.StepOutcome
import org.lemma.browser.agent.StepResult
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.shell.companion.drive.*

/** Real host, approval gate, first command and gateway types. The channel, lock and tab metadata are fixtures. */
object A38BootstrapTest {
    @JvmStatic fun main(args: Array<String>) {
        val direct = Executor(Runnable::run)
        val site = "https://admissions.example.org"
        val task = DriveTaskRef("study_0001")
        val main = ParticipantRef("main_0001")
        val page = JSONObject().put("id", "12345:1").put("scope", "viewport").put("tab", "t1")
            .put("profile", "private").put("title", "Course").put("url", site).put("untrusted", true)
            .put("elements", JSONArray()).put("viewport", JSONObject("""{"width":400,"height":800,"page_height":900,"scroll_y":0}"""))
        val fixture = DriveCommandFixture(page)
        val request = JSONObject().put("task_ref", task.value).put("generation", 1)
        val work = fixture.work(Kind.SNAPSHOT, request)
        val id = work.command().session()
        val trace = mutableListOf<String>()
        val participants = JSONArray()
        val expires = Instant.now().plusSeconds(120).toString()
        val status = JSONObject().put("task", task.value).put("state", "planning").put("generation", 0)
            .put("requests", JSONArray()).put("participants", participants)
        val channel = DriveTaskChannel { op, _, body ->
            if (op !in listOf("events", "status")) trace += op
            when (op) {
                "create" -> JSONObject().put("ref", task.value)
                "events" -> JSONArray()
                "status" -> status
                "invite" -> {
                    check(body.getString("role") == "main" && body.getJSONArray("inputs").length() == 0 &&
                        body.isNull("output") && body.isNull("reports_to"))
                    JSONObject().put("invitation", "one-use").put("expires_at", expires)
                }
                "session_start" -> {
                    check(participants.getJSONObject(0).getString("state") == "active" &&
                        body.getInt("generation") == 0 && body.getString("browser_session_ref") == id.toString())
                    status.put("generation", 1).put("state", "active").put("browser_session_ref", id.toString())
                }
                "tab" -> {
                    val snapshot = body.getJSONObject("snapshot")
                    check(snapshot.getString("site") == site && snapshot.getString("field") == "page")
                    check(!snapshot.has("policy_facts") && !snapshot.has("policy_request"))
                    true
                }
                else -> error("Unexpected operation " + op)
            }
        }
        lateinit var host: AndroidDriveTaskHost
        val decisions = DriveDecisions(direct, direct, { true }, { domain, ref -> host.presented(domain, ref) },
            { host.recheck(it) }, { card, action, allowed, done ->
                check(allowed() && card.domain == "drive-participant-v1" && card.ref == main.value)
                if (action == "grant_scope") {
                    val scope = JSONObject(checkNotNull(card.scope))
                    check(scope.getString("site") == site && scope.getString("resource_ref") == id.toString() &&
                        scope.getString("access") == "read_page" && card.generation == 1)
                } else check(card.scope == null && action == "confirm" && card.generation == 0)
                done(JSONObject().put("action", action))
            }, { envelope, allowed ->
                check(allowed())
                val action = envelope.getString("action")
                trace += action
                if (action == "confirm") participants.getJSONObject(0).put("state", "active")
                true
            }, { host.refresh() })
        host = AndroidDriveTaskHost(channel, direct, direct, { _, _, _ -> null }, decisions, {}, {})
        host.createTask(DriveTaskDraft("Course", "Find a course")) { check(it == task) }
        check(host.needsMain() && host.snapshot()?.sessionRef == null)
        host.inviteMain { check(it?.prompt == "one-use") }
        check(host.needsMain())
        participants.put(JSONObject().put("role", "main").put("ref", main.value).put("display_name", "Main")
            .put("state", "requested").put("revision", 1).put("digest", "a".repeat(64)).put("expires_at", expires))
        host.refresh()
        check(!host.needsMain() && host.snapshot()!!.participants.single().active.not())
        host.confirmParticipant(JoinRef(main.value), true) { check(it == DecisionOutcome.ACCEPTED) }
        val pending = checkNotNull(host.session(id))
        val seat = object : GeckoKitCommands.Seat by fixture {
            override val driveTask = pending
        }
        val commands = GeckoKitCommands({ seat }, {}, null) { false }
        check(commands.execute(work).join().status() == "refused")
        pending.activate()
        check(pending.current() && host.snapshot()?.sessionRef == id.toString())
        val verified = DriveTabBinding("t1", 1, DriveTabProfile.PRIVATE)
        host.nativeCurrent = { session, tab -> pending.current() && session == id && tab.ref == verified.tabRef &&
            tab.version.toLong() == verified.tabVersion && tab.site == site }
        pending.observe(verified, site, listOf(verified))
        host.grantSite(main, host.snapshot()!!.liveTabs.single()) { check(it == DecisionOutcome.ACCEPTED) }
        check(trace == listOf("create", "invite", "confirm", "session_start", "tab", "grant_scope"))
        val snapshot = commands.execute(work).join()
        check(snapshot.status() == "done" && snapshot.payload().getJSONObject("page").getString("profile") == "private")

        // A command can outlive the last authenticated task status even though
        // its gateway lease is still valid. A renewal must see the loss too.
        lateinit var dispatched: Work
        lateinit var applied: Outcome
        val reply = CompletableFuture<Outcome>()
        val held = object : GeckoKitCommands.Seat by seat {
            override fun run(work: Work, steps: List<DriveStep>): CompletableFuture<Outcome> {
                dispatched = work
                val step = steps.single() as DriveStep.OpenTab
                applied = BrowserActReceipt(work, steps).use {
                    it.outcome(listOf(StepResult(step.kind, StepOutcome.APPLIED)))
                }
                return reply
            }
        }
        val opening = JSONObject("""{"source_kind":"standalone","opener_ref":null,"opener_version":null}""")
        val act = fixture.work(Kind.ACT, JSONObject(request.toString()).put("opening", opening)
            .put("steps", JSONArray().put(JSONObject().put("kind", "tab_open").put("url", site))))
        val result = GeckoKitCommands({ held }, {}, null) { false }.execute(act)
        check(dispatched.active().asBoolean && !result.isDone)
        status.put("generation", 2)
        host.refresh()
        check(!pending.current() && act.active().asBoolean)
        check(!dispatched.active().asBoolean) { "An in-flight ACT retained authority after its task generation changed" }
        reply.complete(applied)
        val stopped = result.join()
        check(stopped.status() == "paused" && !stopped.payload().has("page"))
        check(stopped.payload().getJSONArray("results").getJSONObject(0).getString("outcome") == "applied")
        println("A38_BOOTSTRAP_PASS")
    }
}
