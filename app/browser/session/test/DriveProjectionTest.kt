package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.CommandGateway.*
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.DriveTab
import org.lemma.browser.agent.MappedPage
import org.lemma.browser.agent.PageRead
import org.lemma.browser.agent.PageScope
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

object DriveProjectionTest {
    private fun element(i: Int, role: String) = JSONObject()
        .put("ref", "e$i").put("role", role).put("name", "Item $i").put("where", "in_view")

    private fun map(id: String = "123-456:1", entries: JSONArray = JSONArray()) = JSONObject()
        .put("id", id).put("scope", "page").put("untrusted", true).put("title", "Schedule")
        .put("tab", "t1").put("url", "https://example.invalid/")
        .put("viewport", JSONObject("""{"width":400,"height":800,"page_height":4200,"scroll_y":0}"""))
        .put("elements", entries)

    @JvmStatic
    fun main(args: Array<String>) {
        val items = JSONArray()
        val kinds = listOf("checkbox", "radio", "tab", "clickable", "link", "switch", "button",
            "slider", "menuitem", "option")
        kinds.forEachIndexed { index, kind ->
            items.put(element(index + 1, kind).put("states", JSONObject().put("checked", false)
                .put("selected", true).put("filled", true)))
        }
        items.put(element(11, "textbox").put("value", "••••").put("name", "Password field"))
        items.put(element(12, "textbox").put("value", "Pune").put("frame", "https://widget.example"))
        items.put(element(13, "combobox").put("options", JSONArray((1..70).map { element(300 + it, "option") })))
        for (index in 14..200) items.put(element(index, "button"))
        items.put(element(201, "heading").put("level", 2).put("name", "Heading"))
        items.put(element(202, "text").put("value", "hidden").put("name", "Hidden"))
        repeat(20) { items.put(element(203 + it, "text").put("name", "🌻".repeat(600))) }
        val source = map(entries = items)
        val first = DriveProjection.v3("session", "public", source, 0)
        val controls = first.document.getJSONArray("targets")
        check(controls.length() == 150 && first.document.getBoolean("more") && first.document.getInt("next_from") == 150)
        kinds.forEachIndexed { index, kind ->
            val target = controls.getJSONObject(index)
            val states = target.getJSONObject("states")
            check(target.getString("kind") == kind && !states.getBoolean("checked") && states.getBoolean("selected"))
            check(!states.has("filled"))
        }
        check(!controls.getJSONObject(10).has("value") && first.targets.getValue("e11").secureKind == "password")
        check(controls.getJSONObject(11).getString("value") == "Pune")
        check(controls.getJSONObject(11).getString("frame") == "https://widget.example")
        check(controls.getJSONObject(12).getJSONArray("choices").length() == 50)
        val text = first.document.getJSONArray("text")
        check(text.getJSONObject(0).getString("t") == "h2" && !text.toString().contains("Hidden"))
        check((0 until text.length()).sumOf {
            val value = text.getJSONObject(it).getString("s")
            value.codePointCount(0, value.length).also { length -> check(length <= 500) }
        } == 8000)
        val second = DriveProjection.v3("session", "public", source, 150)
        check(second.targets.size == 50 && second.targets.keys.first() == "e151")
        check(!second.document.getBoolean("more") && !second.document.has("next_from"))
        val mixed = JSONObject().put("checked", "mixed").put("pressed", "mixed")
        val payload = DriveCommandFixture(map(entries = JSONArray().put(element(1, "checkbox").put("states", mixed))))
            .execute(Kind.SNAPSHOT, JSONObject().put("scope", "page").put("from", 0)).payload()
        val terminal = payload.getJSONObject("document")
        check(!terminal.getBoolean("more") && !terminal.has("next_from"))
        val state = terminal.getJSONArray("targets").getJSONObject(0).getJSONObject("states")
        check(state.getString("checked") == "mixed" && state.getString("pressed") == "mixed")
        args.firstOrNull()?.let { java.io.File(it).writeText(payload.toString()) }
        val simple = map(entries = JSONArray().put(element(1, "button")).put(element(2, "text")))
        val legacy = JSONObject().put("session_id", "session").put("snapshot_ref", "public").put("summary", "Schedule Item 2")
            .put("targets", JSONArray().put(JSONObject().put("target_ref", "e1").put("kind", "button").put("label", "Item 1")))
        check(DriveProjection.v1("session", "public", simple).document.toString() == legacy.toString())
        semanticRuns()
        stablePagination()
        commands(source)
        println("A36_DRIVE_PROJECTION_PASS")
    }

    private fun semanticRuns() {
        val frame = "https://widget.example"
        val entries = JSONArray()
            .put(element(1, "heading").put("level", 2).put("frame", frame))
            .put(element(2, "text").put("text_kind", "td").put("frame", frame))
            .put(element(3, "text").put("text_kind", "label"))
            .put(element(4, "text").put("text_kind", "caption"))
            .put(element(5, "text").put("text_kind", "button"))
            .put(element(6, "text").put("text_kind", "label").put("value", "redacted"))
            .put(element(7, "textbox").put("type", "password").put("text_kind", "caption").put("value", "••••"))
            .put(element(8, "clickable").put("text_kind", "label"))
            .put(element(9, "textbox").put("text_kind", "label"))
            .put(element(10, "textbox").put("text_kind", "label").put("value", "Do not read"))
            .put(element(11, "text").put("text_kind", "li"))
            .put(element(12, "text").put("text_kind", "alert"))
            .put(element(13, "text").put("text_kind", "dialog"))
        val doc = DriveCommandFixture(map(entries = entries)).execute(Kind.SNAPSHOT,
            JSONObject().put("scope", "viewport").put("from", 0)).payload().getJSONObject("document")
        val text = doc.getJSONArray("text")
        check(List(text.length()) { text.getJSONObject(it).getString("t") } ==
            listOf("h2", "td", "label", "caption", "p", "label", "label", "li", "alert", "dialog"))
        check(List(text.length()) { text.getJSONObject(it).getString("s") } ==
            listOf(1, 2, 3, 4, 5, 8, 9, 11, 12, 13).map { "Item $it" })
        check(!doc.getJSONArray("targets").getJSONObject(0).has("value"))
        val old = DriveProjection.v1("session", "public", map(entries = entries)).document
        val ordinary = JSONArray(entries.toString())
        for (index in 0 until ordinary.length()) ordinary.getJSONObject(index).remove("text_kind")
        check(old.toString() == DriveProjection.v1("session", "public", map(entries = ordinary)).document.toString())
    }

    private fun stablePagination() {
        val elements = JSONArray()
        for (index in 1..151) elements.put(element(index, "button"))
        val fixture = DriveCommandFixture(map(entries = elements))
        fun read(from: Int) = fixture.execute(Kind.SNAPSHOT, JSONObject().put("scope", "page").put("from", from))
        val first = read(0).payload().getJSONObject("document")
        val ref = first.getString("snapshot_ref")
        check(first.getInt("next_from") == 150)
        // The same mutable page object can be re-used by the seat. A later slice must
        // still point at the published e151, even after a refused out-of-range request.
        elements.getJSONObject(150).put("ref", "e152").put("name", "Changed after publication")
        val past = read(152)
        check(past.status() == "refused" && past.payload().getString("code") == "invalid_request")
        val last = read(150).payload().getJSONObject("document")
        check(last.getString("snapshot_ref") == ref && !last.getBoolean("more"))
        val target = last.getJSONArray("targets").getJSONObject(0)
        check(target.getString("target_ref") == "e151" && target.getString("label") == "Item 151")
        fixture.data.put("url", "https://example.invalid/next")
        check(read(150).payload().getString("code") == "stale_ref")
        val act = JSONObject().put("snapshot_ref", ref).put("steps",
            JSONArray().put(JSONObject().put("kind", "click").put("target_ref", "e151")))
        check(fixture.execute(Kind.ACT, act).status() == "stale_ref" && fixture.actions == 0)
    }

    private fun commands(source: JSONObject) {
        val fixture = DriveCommandFixture(source)
        val page = JSONObject().put("scope", "page").put("from", 0)
        val result = fixture.execute(Kind.SNAPSHOT, page).payload().getJSONObject("document")
        check(fixture.request.scope == PageScope.PAGE)
        check(fixture.request.publish)
        val ref = result.getString("snapshot_ref")
        fixture.data = map("123-456:2", JSONArray().put(element(1, "button")))
        val next = fixture.execute(Kind.SNAPSHOT, JSONObject().put("scope", "page").put("from", 150))
            .payload().getJSONObject("document")
        check(!fixture.request.publish)
        check(next.getString("snapshot_ref") == ref && next.getJSONArray("targets").length() == 50)
        val act = JSONObject().put("snapshot_ref", ref).put("steps",
            JSONArray().put(JSONObject().put("kind", "click").put("target_ref", "e1")))
        check(fixture.execute(Kind.ACT, act).status() == "done")
        fixture.data = map("999-999:1", JSONArray().put(element(1, "button")))
        check(fixture.execute(Kind.ACT, act).status() == "done")
        check(fixture.execute(Kind.ACT, act).status() == "stale_ref")
        check(fixture.actions == 2)
        // A page turn and post-action reads must never replace the document's public map.
        val lifetime = DriveCommandFixture(source)
        val retained = lifetime.execute(Kind.SNAPSHOT, page).payload().getJSONObject("document")
        val target = JSONObject(act.toString()).put("snapshot_ref", retained.getString("snapshot_ref"))
        repeat(12) { index ->
            lifetime.data = map("123-456:${index + 2}", JSONArray().put(element(2, "button")))
            check(lifetime.execute(Kind.ACT, target).status() == "done")
            check(!lifetime.request.publish)
            check(lifetime.lastTarget?.snapshotId == "123-456:1")
        }
        lifetime.execute(Kind.SCREENSHOT, JSONObject().put("marks", true))
        check(!lifetime.request.publish)
        val legacyRead = fixture.execute(Kind.SNAPSHOT, JSONObject(), 1).payload().getJSONObject("document")
        check(!fixture.request.publish)
        act.put("snapshot_ref", legacyRead.getString("snapshot_ref"))
        check(fixture.execute(Kind.ACT, act, 3).status() == "done")
        val fullRead = fixture.execute(Kind.SNAPSHOT, page).payload().getJSONObject("document")
        act.put("snapshot_ref", fullRead.getString("snapshot_ref"))
        check(fixture.execute(Kind.ACT, act, 1).status() == "done")
        check(fixture.execute(Kind.ACT, act, 3).status() == "done")
        val secret = DriveCommandFixture(map(entries = JSONArray().put(element(1, "textbox").put("name", "Password field").put("value", "••••"))))
        val secureRef = secret.execute(Kind.SNAPSHOT, page).payload().getJSONObject("document").getString("snapshot_ref")
        val fill = JSONObject().put("kind", "secure_fill").put("target_ref", "e1").put("fill_kind", "password")
        val args = JSONObject().put("steps", JSONArray().put(fill)).put("snapshot_ref", secureRef)
        check(secret.execute(Kind.ACT, args, 3).payload().opt("code") == "unsupported_step" && secret.actions == 0)
        check(secret.execute(Kind.ACT, args, 1).status() == "done" && secret.actions == 1)
        for (version in listOf(1, 2)) {
            val doc = fixture.execute(Kind.SNAPSHOT, JSONObject(), version).payload().getJSONObject("document")
            check(doc.has("summary") && !doc.has("version"))
            act.put("snapshot_ref", doc.getString("snapshot_ref"))
            check(fixture.execute(Kind.ACT, act, version).status() == "done")
            check(fixture.execute(Kind.ACT, act, version).status() == "stale_ref")
        }
    }
}

/** Only the guarded I/O port is substituted. All command parsing and projection uses production code. */
internal class DriveCommandFixture(var data: JSONObject) : GeckoKitCommands.Seat {
    var actions = 0
    var lastTarget: org.lemma.browser.agent.ElementRef? = null
    var active = true
    var request = PageRead()
    override val ownerOpening = false
    override fun activeTab() = "t1"
    override fun read(work: Work, request: PageRead): CompletableFuture<MappedPage> {
        this.request = request
        return CompletableFuture.completedFuture(MappedPage(data))
    }
    override fun listTabs(work: Work) = CompletableFuture.completedFuture(emptyList<DriveTab>())
    override fun run(work: Work, steps: List<DriveStep>): CompletableFuture<Outcome> {
        lastTarget = (steps.firstOrNull() as? DriveStep.Click)?.target
        actions++
        return CompletableFuture.completedFuture(Outcome.done(JSONObject().put("kind", "steps")))
    }
    private val commands = GeckoKitCommands({ this }, {}, null) { false }
    private val now = Instant.now()
    private val permit = Permit(Mode.DRIVE, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, now.plusSeconds(60))
    fun work(kind: Kind, args: JSONObject, protocol: Int = 3): Work {
        val command = Queued(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            permit.session(), permit.grant(), 1, 1, protocol, kind, now, permit.ends(), "nonce")
        val claim = Claimed(command.id(), command.device(), command.session(), protocol, kind, now, permit.ends(), "nonce", args)
        return Work(command, claim, permit) { active }
    }
    fun execute(kind: Kind, args: JSONObject, protocol: Int = 3): Outcome =
        commands.execute(work(kind, args, protocol)).join()
}
