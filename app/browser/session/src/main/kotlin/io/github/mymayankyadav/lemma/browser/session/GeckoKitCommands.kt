package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.drive.DriveTaskBinding
import io.github.mymayankyadav.lemma.browser.drive.DriveTabOpening
import io.github.mymayankyadav.lemma.browser.securefill.MaskedFillTarget
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.DriveTab
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.MappedPage
import org.lemma.browser.agent.PageRead
import org.lemma.browser.agent.PageScope
import org.lemma.browser.agent.ScrollDirection
import org.lemma.browser.securefill.FillKind
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Adapts the fixed Core command vocabulary to the Kit's guarded seat. */
class GeckoKitCommands(
    private val guardedSeat: () -> Seat?,
    private val pauseSeat: () -> Unit,
    private val history: History?,
    private val allowHistory: () -> Boolean,
) : BrowserSessionHost.Kit {
    interface Seat {
        val ownerOpening: Boolean
        val driveTask: DriveTaskBinding? get() = null
        val privateTabProfiles: Boolean get() = false
        fun activeTab(): String?
        fun read(work: Work, request: PageRead = PageRead()): CompletableFuture<MappedPage>
        fun listTabs(work: Work): CompletableFuture<List<DriveTab>>
        fun run(work: Work, steps: List<DriveStep>): CompletableFuture<Outcome>
    }

    fun interface History {
        fun read(work: Work, count: Int): CompletableFuture<Outcome>
    }

    private data class Snapshot(
        val session: UUID,
        val publicRef: String,
        val kitRef: String,
        val targets: Map<String, DriveProjection.Target>,
        val source: JSONObject? = null,
        val scope: PageScope? = null,
    )
    private var snapshot: Snapshot? = null

    /** Keep no pixels. The Kit independently verifies geometry, document epoch, scroll and target at dispatch. */
    private var latest: DriveScreenshotUpload.Shot? = null

    override fun execute(work: Work): CompletableFuture<Outcome> {
        if (!work.active().asBoolean) return completed(Outcome.refused("owner_required"))
        val seat = guardedSeat() ?: return completed(Outcome.refused("offline"))
        if (seat.ownerOpening) return completed(Outcome.refused("owner_required"))
        return try {
            val original = work.claim().args()
            val task = seat.driveTask
            val args = if (original.has("task_ref") || original.has("generation")) {
                if (task?.matches(work, original) != true) return completed(Outcome.refused("denied"))
                JSONObject(original.toString()).apply { remove("task_ref"); remove("generation") }
            } else {
                if (task != null) return completed(Outcome.refused("denied"))
                original
            }
            // The gateway lease can outlive a linked generation. Keep the same
            // command, claim and permit, but check both authorities on each use.
            val guarded = if (task == null) work else Work(work.command(), work.claim(), work.permit()) {
                work.active().asBoolean && task.current()
            }
            when (guarded.command().kind()) {
                Kind.SNAPSHOT, Kind.NEXT -> readSnapshot(guarded, seat, args)
                Kind.TABS -> {
                    require(args.length() == 0)
                    seat.listTabs(guarded).thenApply { tabs ->
                        if (!guarded.active().asBoolean) Outcome.refused("owner_required")
                        else list("tabs", "tabs", tabs.map { it.id to it.title })
                    }
                }
                Kind.HISTORY -> {
                    require(args.length() == 1)
                    val count = WireValues.integer(args, "limit")
                    require(count in 1L..20)
                    if (!allowHistory()) completed(Outcome.refused("denied"))
                    else history?.read(guarded, count.toInt()) ?: completed(Outcome.refused("unsupported"))
                }
                Kind.SCREENSHOT -> screenshot(guarded, seat, args)
                Kind.ACT -> run(guarded, seat, args)
                else -> completed(Outcome.refused("unsupported"))
            }
        } catch (_: IllegalArgumentException) {
            completed(Outcome.refused("invalid_request"))
        } catch (_: org.json.JSONException) {
            completed(Outcome.refused("invalid_request"))
        }
    }

    private fun readSnapshot(work: Work, seat: Seat, args: JSONObject): CompletableFuture<Outcome> {
        val v3 = work.command().protocol() == 3
        val session = work.command().session()
        if (!v3) {
            require(args.length() == 0)
            snapshot = null
            return seat.read(work).thenApply { page ->
                if (!work.active().asBoolean) return@thenApply Outcome.refused("owner_required")
                val ref = UUID.randomUUID().toString()
                val projection = DriveProjection.v1(session.toString(), ref, page.data)
                snapshot = Snapshot(session, ref, projection.kitRef, projection.targets)
                snapshotResult(projection)
            }
        }
        require(work.command().kind() == Kind.SNAPSHOT && work.permit().mode() == Mode.DRIVE)
        require(args.keys().asSequence().all { it == "scope" || it == "from" })
        val scope = when (if (args.has("scope")) WireValues.text(args, "scope") else "viewport") {
            "viewport" -> PageScope.VIEWPORT
            "page" -> PageScope.PAGE
            else -> throw IllegalArgumentException("Unknown scope")
        }
        val from = if (args.has("from")) WireValues.integer(args, "from").also {
            require(it in 0..Int.MAX_VALUE.toLong())
        }.toInt() else 0
        val previous = snapshot?.takeIf { it.session == session && it.scope == scope && from > 0 }
        if (from > 0 && previous == null) return completed(Outcome.refused("stale_ref"))
        if (from == 0) snapshot = null
        // Every page gets a guarded current-document check. Pagination itself uses the original
        // immutable read so dynamic insertions cannot shift a control into the requested slice.
        return seat.read(work, PageRead(scope = scope, publish = from == 0)).thenApply { page ->
            if (!work.active().asBoolean) return@thenApply Outcome.refused("owner_required")
            if (previous != null && (snapshot !== previous || !sameDocument(previous, page.data))) {
                snapshot = null
                return@thenApply Outcome.refused("stale_ref")
            }
            // MappedPage.data and its nested arrays are mutable. Retain a private copy of
            // the published read so a subsequent seat update cannot change later slices.
            val source = previous?.source ?: JSONObject(page.data.toString())
            val ref = previous?.publicRef ?: UUID.randomUUID().toString()
            val projection = try {
                DriveProjection.v3(session.toString(), ref, source, from)
            } catch (_: DriveProjection.InvalidOffset) {
                return@thenApply Outcome.refused("invalid_request")
            }
            snapshot = Snapshot(session, ref, projection.kitRef,
                previous?.targets.orEmpty() + projection.targets, source, scope)
            snapshotResult(projection).also {
                if (seat.driveTask != null || seat.privateTabProfiles) {
                    it.payload().put("page", pageIdentity(page.data, profileRequired = true, privateOnly = seat.driveTask == null))
                }
            }
        }
    }

    private fun sameDocument(prior: Snapshot, data: JSONObject): Boolean =
        prior.source?.opt("tab") == data.opt("tab") &&
            prior.source?.opt("url") == data.opt("url") &&
            DriveProjection.sameDocument(prior.kitRef, data.optString("id"))

    private fun observeDocument(data: JSONObject) {
        val last = snapshot
        if (last != null && !sameDocument(last, data)) snapshot = null
    }

    private fun pageIdentity(data: JSONObject, profileRequired: Boolean, privateOnly: Boolean = false) = JSONObject()
        .put("url", WireValues.text(data, "url").also { raw ->
            require(raw.length in 1..2048 && raw.none { it.isISOControl() })
            val url = java.net.URI.create(raw)
            require(url.scheme in setOf("http", "https") && !url.host.isNullOrEmpty() && url.userInfo == null)
        })
        .put("title", DriveProjection.clean(data.optString("title"), 500))
        .put("tab", WireValues.text(data, "tab").also { require(it.matches(Regex("t[1-5]"))) })

        .also { result ->
            if (profileRequired || data.has("profile")) {
                val profile = WireValues.text(data, "profile")
                require(profile == "private" || !privateOnly && profile == "personal")
                result.put("profile", profile)
            }
        }

    private fun snapshotResult(projection: DriveProjection.Projection): Outcome =
        Outcome.done(JSONObject().put("kind", "snapshot").put("document", projection.document))

    private fun screenshot(work: Work, seat: Seat, args: JSONObject): CompletableFuture<Outcome> {
        require(work.command().protocol() == 3 && work.permit().mode() == Mode.DRIVE)
        val request = DriveScreenshotUpload.request(args)
        latest = null
        return seat.read(work, request).thenApply { page ->
            if (!work.active().asBoolean) return@thenApply Outcome.refused("owner_required")
            observeDocument(page.data)
            val visual = page.visual ?: return@thenApply Outcome.refused("unavailable")
            if (visual.tabId != seat.activeTab()) return@thenApply Outcome.refused("stale_screenshot")
            val envelope = DriveScreenshotUpload.from(page) ?: return@thenApply Outcome.refused("unavailable")
            if (seat.driveTask != null || seat.privateTabProfiles) {
                envelope.getJSONObject("payload").put("page",
                    pageIdentity(page.data, profileRequired = true, privateOnly = seat.driveTask == null))
            }
            val outcome = Outcome.screenshot(work, envelope)
            if (!work.active().asBoolean) return@thenApply Outcome.refused("owner_required")
            if (outcome.status() == "done") {
                latest = DriveScreenshotUpload.Shot(work.command().session(), visual.tabId, visual.ref.id, visual.width, visual.height)
            }
            outcome
        }
    }

    private fun run(work: Work, seat: Seat, args: JSONObject): CompletableFuture<Outcome> {
        if (work.permit().mode() != Mode.DRIVE) return completed(Outcome.refused("denied"))
        if (work.command().protocol() == 3) {
            val task = seat.driveTask
            require(args.keys().asSequence().all { it == "steps" || it == "snapshot_ref" ||
                (it == "opening" && (task != null || seat.privateTabProfiles)) })
            val ref = if (args.has("snapshot_ref")) WireValues.text(args, "snapshot_ref").also {
                require(WireValues.opaque(it))
            } else null
            val current = snapshot?.takeIf {
                it.publicRef == ref && it.session == work.command().session() &&
                    (it.source == null || it.source.opt("tab") == seat.activeTab())
            }
            val typed = try {
                DriveStepsV3.parseBatch(args.getJSONArray("steps")) { targetRef ->
                    current?.targets?.get(targetRef)?.let { target ->
                        DriveStepsV3.Target(ElementRef(current.kitRef, targetRef),
                            target.kind, target.options, target.secureKind)
                    }
                }
            } catch (_: DriveStepsV3.UnsupportedStep) {
                return completed(Outcome.refused("unsupported_step"))
            } catch (stale: DriveStepsV3.StaleRef) {
                return completed(Outcome("stale_ref", JSONObject().put("target_ref", stale.ref)))
            }
            // L62 keeps secure-fill proofs on the audited v1 claim path. Never run a mixed
            // batch whose receipt could omit the proof for a completed fill.
            if (typed.any { it is DriveStep.SecureFill }) return completed(Outcome.refused("unsupported_step"))
            if (typed.any { !DriveScreenshotUpload.validPoint(latest, work.command().session(), seat.activeTab(), it) }) return completed(Outcome.refused("stale_screenshot"))
            // B48's guarded seat validates document and screenshot binding at dispatch.
            // No alternate input path: the command fence and audited receipt still own the batch.
            val bound = if (task == null && !args.has("opening")) typed else DriveTabOpening.bind(typed,
                if (args.has("opening")) args.getJSONObject("opening") else null)
            return perform(work, seat, bound)
        }
        val ref = WireValues.text(args, "snapshot_ref")
        require(WireValues.opaque(ref) && args.length() == 2)
        val current = snapshot?.takeIf { it.publicRef == ref && it.session == work.command().session() &&
            (it.source == null || it.source.opt("tab") == seat.activeTab()) }
            ?: return completed(Outcome("stale_ref", JSONObject().put("target_ref", ref)))
        val steps = args.getJSONArray("steps")
        require(steps.length() in 1..5)
        val typed = ArrayList<DriveStep>(steps.length())
        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            val name = WireValues.text(step, "kind")
            if (name == "scroll") {
                require(step.length() == 3)
                val direction = when (step.get("direction")) {
                    "up" -> ScrollDirection.UP
                    "down" -> ScrollDirection.DOWN
                    else -> throw IllegalArgumentException("Invalid scroll")
                }
                val count = WireValues.integer(step, "viewport_steps")
                require(count in 1L..3)
                typed += DriveStep.Scroll(direction, count.toInt())
                continue
            }
            val targetRef = WireValues.text(step, "target_ref")
            require(WireValues.opaque(targetRef))
            val target = current.targets[targetRef]
                ?: return completed(Outcome("stale_ref", JSONObject().put("target_ref", targetRef)))
            require(MaskedFillTarget.allowsCommand(target.secureKind, name,
                step.opt("fill_kind") as? String))
            val element = ElementRef(current.kitRef, targetRef)
            val fields = step.length() - if (step.has("rule_ref") && WireValues.opaque(WireValues.text(step, "rule_ref"))) 1 else 0
            typed += when (name) {
                "navigate" -> {
                    require(fields == 2 && target.kind == "link")
                    DriveStep.Click(element)
                }
                "click" -> {
                    require(fields == 2)
                    DriveStep.Click(element)
                }
                "fill_text" -> {
                    val filling = WireValues.text(step, "text")
                    require(fields == 3 && target.kind == "field" && filling.codePointCount(0, filling.length) in 1..300)
                    DriveStep.Type(element, filling)
                }
                "secure_fill" -> {
                    require(step.length() == 3 && target.kind == "field")
                    val kind = when (WireValues.text(step, "fill_kind")) {
                        FillKind.CODE.wireName -> FillKind.CODE
                        FillKind.PASSWORD.wireName -> FillKind.PASSWORD
                        else -> throw IllegalArgumentException("Invalid secure fill kind")
                    }
                    DriveStep.SecureFill(element, kind)
                }
                "select" -> {
                    val option = WireValues.text(step, "option_ref")
                    require(fields == 3 && target.kind in setOf("field", "select") && option in target.options)
                    DriveStep.Select(element, ElementRef(current.kitRef, option))
                }
                else -> throw IllegalArgumentException("Invalid step")
            }
        }
        if (current.source != null) return perform(work, seat, typed)
        snapshot = null
        return if (work.active().asBoolean) seat.run(work, typed)
            else completed(Outcome.refused("owner_required"))
    }

    private fun perform(work: Work, seat: Seat, typed: List<DriveStep>): CompletableFuture<Outcome> {
        if (!work.active().asBoolean) return completed(Outcome.refused("owner_required"))
        return seat.run(work, typed).thenCompose { outcome ->
            val result = outcome.payload()
            val protected = result.has("audit") || result.has("payment")
            fun withoutPage(): Outcome {
                snapshot = null
                latest = null
                // A post-read cannot undo input. Preserve every applied row without claiming
                // a fresh page, even when the owner paused after the last effect.
                return if (!protected && work.command().protocol() == 3 && outcome.status() == "done")
                    Outcome("paused", result) else outcome
            }
            if (!work.active().asBoolean || outcome.status() in setOf("paused", "handed_over") || protected) {
                return@thenCompose completed(withoutPage())
            }
            val reading = try {
                seat.read(work)
            } catch (_: Exception) {
                return@thenCompose completed(withoutPage())
            }
            reading.handle { page, failure ->
                if (failure != null || !work.active().asBoolean || page?.data?.opt("untrusted") != true) {
                    return@handle withoutPage()
                }
                try {
                    observeDocument(page.data)
                    if (work.command().protocol() == 3) {
                        val profiled = work.claim().args().has("opening") || seat.privateTabProfiles || seat.driveTask != null
                        result.put("page", pageIdentity(page.data, profileRequired = profiled,
                            privateOnly = profiled && seat.driveTask == null))
                    }
                    outcome
                } catch (_: IllegalArgumentException) {
                    withoutPage()
                } catch (_: org.json.JSONException) {
                    withoutPage()
                }
            }
        }
    }

    private fun list(kind: String, key: String, items: List<Pair<String, String>>): Outcome {
        val labels = JSONArray()
        items.take(20).forEach { (id, title) ->
            if (WireValues.opaque(id)) labels.put(JSONObject().put("tab_ref", id)
                .put("title", DriveProjection.clean(title, 120).ifEmpty { "Browser tab" }))
        }
        return Outcome.done(JSONObject().put("kind", kind).put(key, labels))
    }

    override fun pause() {
        snapshot = null
        latest = null
        pauseSeat()
    }

    private fun completed(result: Outcome) = CompletableFuture.completedFuture(result)
}
