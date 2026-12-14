package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.securefill.MaskedFillTarget
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.ScrollDirection
import org.lemma.browser.securefill.FillKind
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Adapts the fixed Core command vocabulary to the Kit's guarded seat. */
class GeckoKitCommands(
    private val guardedSeat: () -> GeckoKitSeat?,
    private val pauseSeat: () -> Unit,
    private val history: GeckoKitHistory?,
    private val allowHistory: () -> Boolean,
) : BrowserSessionHost.Kit {
    private data class Target(val kind: String, val options: Set<String>, val secureKind: String?)
    private data class Snapshot(val publicRef: String, val kitRef: String, val targets: Map<String, Target>)
    private var snapshot: Snapshot? = null

    override fun execute(work: Work): CompletableFuture<Outcome> {
        if (!work.active().asBoolean) return completed(Outcome.refused("owner_required"))
        val seat = guardedSeat() ?: return completed(Outcome.refused("offline"))
        if (seat.ownerOpening) return completed(Outcome.refused("owner_required"))
        val args = work.claim().args()
        return try {
            when (work.command().kind()) {
                Kind.SNAPSHOT, Kind.NEXT -> {
                    require(args.length() == 0)
                    snapshot = null
                    seat.read(work).thenApply { page ->
                        if (!work.active().asBoolean) Outcome.refused("owner_required")
                        else project(work, page.data)
                    }
                }
                Kind.TABS -> {
                    require(args.length() == 0)
                    seat.listTabs(work).thenApply { tabs ->
                        if (!work.active().asBoolean) Outcome.refused("owner_required")
                        else list("tabs", "tabs", tabs.map { it.id to it.title })
                    }
                }
                Kind.HISTORY -> {
                    require(args.length() == 1)
                    val count = WireValues.integer(args, "limit")
                    require(count in 1L..20)
                    if (!allowHistory()) completed(Outcome.refused("denied"))
                    else history?.read(work, count.toInt()) ?: completed(Outcome.refused("unsupported"))
                }
                Kind.ACT -> run(work, seat, args)
                else -> completed(Outcome.refused("unsupported"))
            }
        } catch (_: IllegalArgumentException) {
            completed(Outcome.refused("invalid_request"))
        } catch (_: org.json.JSONException) {
            completed(Outcome.refused("invalid_request"))
        }
    }

    private fun project(work: Work, data: JSONObject): Outcome {
        require(data.opt("untrusted") == true)
        val kitRef = WireValues.text(data, "id")
        require(kitRef.matches(Regex("[0-9-]{5,40}:[1-9][0-9]{0,10}")))
        val elements = data.getJSONArray("elements")
        val entries = JSONArray()
        val targets = linkedMapOf<String, Target>()
        for (i in 0 until elements.length()) {
            val element = elements.getJSONObject(i)
            val label = clean(element.optString("name"))
            if (label.isEmpty()) continue
            val ref = element.optString("ref").takeIf { it.matches(Regex("e[1-9][0-9]{0,10}")) } ?: continue
            if (element.optJSONObject("states")?.optBoolean("disabled") == true || ref in targets) continue
            val secureKind = MaskedFillTarget.kind(element)
            val kind = when (element.optString("role")) {
                "link" -> "link"
                "button", "summary" -> "button"
                "textbox", "combobox", "spinbutton", "searchbox" ->
                    if (element.has("value") && secureKind == null || element.optJSONObject("states")?.optBoolean("readonly") == true) continue
                    else "field"
                else -> continue
            }
            val target = JSONObject().put("target_ref", ref).put("kind", kind).put("label", label)
            val options = mutableSetOf<String>()
            val choices = JSONArray()
            val source = element.optJSONArray("options")
            if (kind == "field" && secureKind == null && source != null) {
                for (j in 0 until source.length()) {
                    val opt = source.getJSONObject(j)
                    if (opt.optBoolean("disabled")) continue
                    val option = opt.optString("ref").takeIf { it.matches(Regex("e[1-9][0-9]{0,10}")) } ?: continue
                    val name = clean(opt.optString("name"))
                    if (name.isEmpty()) continue
                    if (!options.add(option)) continue
                    choices.put(JSONObject().put("option_ref", option).put("label", name))
                    if (choices.length() == 20) break
                }
            }
            if (kind == "field" && choices.length() > 0) target.put("choices", choices)
            targets[ref] = Target(kind, options, secureKind)
            entries.put(target)
            if (entries.length() == 20) break
        }
        val publicRef = UUID.randomUUID().toString()
        snapshot = Snapshot(publicRef, kitRef, targets)
        val title = clean(data.optString("title"))
        val content = buildString {
            if (title.isNotEmpty()) append(title)
            for (i in 0 until elements.length()) {
                val element = elements.getJSONObject(i)
                val role = element.opt("role")
                if ((role != "text" && role != "heading") || length >= 160) continue
                val text = clean(element.optString("name"))
                if (text.isNotEmpty()) {
                    if (isNotEmpty()) append(' ')
                    append(text)
                }
            }
        }
        val document = JSONObject().put("session_id", work.command().session().toString())
            .put("snapshot_ref", publicRef).put("summary", clean(content).ifEmpty { "Visible page" })
            .put("targets", entries)
        return Outcome.done(JSONObject().put("kind", "snapshot").put("document", document))
    }

    private fun run(work: Work, seat: GeckoKitSeat, args: JSONObject): CompletableFuture<Outcome> {
        if (work.permit().mode() != Mode.DRIVE) return completed(Outcome.refused("denied"))
        if (work.command().protocol() == 3) {
            require(args.length() == if (args.has("snapshot_ref")) 2 else 1)
            val ref = if (args.has("snapshot_ref")) WireValues.text(args, "snapshot_ref").also {
                require(WireValues.opaque(it))
            } else null
            val current = snapshot?.takeIf { it.publicRef == ref }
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
            // B48's guarded seat validates document and screenshot binding at dispatch.
            // No alternate input path: the command fence and audited receipt still own the batch.
            return if (work.active().asBoolean) seat.run(work, typed)
                else completed(Outcome.refused("owner_required"))
        }
        val ref = WireValues.text(args, "snapshot_ref")
        require(WireValues.opaque(ref) && args.length() == 2)
        val current = snapshot?.takeIf { it.publicRef == ref }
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
                    require(fields == 3 && target.kind == "field" && option in target.options)
                    DriveStep.Select(element, ElementRef(current.kitRef, option))
                }
                else -> throw IllegalArgumentException("Invalid step")
            }
        }
        snapshot = null
        return if (work.active().asBoolean) seat.run(work, typed)
            else completed(Outcome.refused("owner_required"))
    }

    private fun list(kind: String, key: String, items: List<Pair<String, String>>): Outcome {
        val labels = JSONArray()
        items.take(20).forEach { (id, title) ->
            if (WireValues.opaque(id)) labels.put(JSONObject().put("tab_ref", id)
                .put("title", clean(title, 120).ifEmpty { "Browser tab" }))
        }
        return Outcome.done(JSONObject().put("kind", kind).put(key, labels))
    }

    override fun pause() {
        snapshot = null
        pauseSeat()
    }

    private fun completed(result: Outcome) = CompletableFuture.completedFuture(result)

    private fun clean(value: String, limit: Int = 160): String {
        val text = value.replace(Regex("[<>\\u0000-\\u001f\\u007f-\\u009f\\u202a-\\u202e\\u2066-\\u2069]"), " ").trim()
        val count = text.codePointCount(0, text.length)
        return text.substring(0, text.offsetByCodePoints(0, minOf(limit, count)))
    }
}
