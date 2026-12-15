package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.securefill.MaskedFillTarget
import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONArray
import org.json.JSONObject

/** Only the kit's already redacted map is accepted; no DOM or Android access here. */
internal object DriveProjection {
    class InvalidOffset : IllegalArgumentException("Offset exceeds the published target count")
    data class Target(val kind: String, val options: Set<String>, val secureKind: String?)
    data class Projection(val kitRef: String, val targets: Map<String, Target>, val document: JSONObject)

    fun v1(session: String, publicRef: String, data: JSONObject): Projection {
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
        val document = JSONObject().put("session_id", session)
            .put("snapshot_ref", publicRef).put("summary", clean(content).ifEmpty { "Visible page" })
            .put("targets", entries)
        return Projection(kitRef, targets, document)
    }

    private val refPattern = Regex("e[1-9][0-9]{0,10}")
    private val kitPattern = Regex("[0-9-]{5,40}:[1-9][0-9]{0,10}")
    private val stateNames = listOf("checked", "expanded", "selected", "pressed", "disabled", "required", "invalid", "focused")
    private val positions = setOf("in_view", "above", "below")

    /** The snapshot ID's prefix is allocated once per kit document, not per read. */
    fun sameDocument(first: String, second: String): Boolean =
        first.matches(kitPattern) && second.matches(kitPattern) &&
            first.substringBefore(':') == second.substringBefore(':')

    fun v3(session: String, publicRef: String, data: JSONObject, from: Int): Projection {
        require(data.opt("untrusted") == true && from >= 0)
        val kitRef = WireValues.text(data, "id")
        require(kitRef.matches(kitPattern))
        val tab = WireValues.text(data, "tab")
        require(tab.matches(Regex("t[1-5]")))
        val sourceViewport = data.getJSONObject("viewport")
        val viewport = JSONObject()
        for (key in listOf("width", "height", "scroll_y", "page_height")) {
            val number = WireValues.integer(sourceViewport, key)
            require(number in 0..Int.MAX_VALUE.toLong())
            if (key == "width" || key == "height") require(number > 0)
            viewport.put(key, number)
        }
        val elements = data.getJSONArray("elements")
        val all = ArrayList<JSONObject>()
        val targets = linkedMapOf<String, Target>()
        val seen = mutableSetOf<String>()
        val text = JSONArray()
        var remaining = 8000
        for (i in 0 until elements.length()) {
            val element = elements.getJSONObject(i)
            val role = element.optString("role")
            val secureKind = MaskedFillTarget.kind(element)
            val masked = secureKind != null || element.opt("value") == "••••" ||
                element.optString("type") == "password"
            val tag = when (role) {
                "heading" -> element.optInt("level").takeIf { it in 1..6 }?.let { "h$it" } ?: "p"
                "h1", "h2", "h3", "h4", "h5", "h6", "p", "li", "td", "label", "alert", "dialog", "caption" -> role
                // The Kit classifies already-cleaned text runs without changing their legacy role.
                // Only a Kit-proven label may use a control name. A field value is never text.
                "text" -> when (element.opt("text_kind")) {
                    "td" -> "td"
                    "label" -> "label"
                    "caption" -> "caption"
                    "li" -> "li"
                    "alert" -> "alert"
                    "dialog" -> "dialog"
                    else -> "p"
                }
                "clickable", "textbox", "searchbox", "spinbutton", "combobox", "checkbox", "radio", "slider" ->
                    if (element.opt("text_kind") == "label") "label" else null
                "paragraph" -> "p"
                "listitem" -> "li"
                "cell", "gridcell", "columnheader", "rowheader" -> "td"
                else -> null
            }
            if (tag != null && remaining > 0 && !masked && !element.has("value")) {
                val name = clean(element.optString("name"), minOf(500, remaining))
                if (name.isNotEmpty()) {
                    text.put(JSONObject().put("t", tag).put("s", name))
                    remaining -= name.codePointCount(0, name.length)
                }
            }
            val sourceOptions = element.optJSONArray("options")
            val kind = when (role) {
                "link", "button", "checkbox", "radio", "switch", "tab", "menuitem", "option", "slider", "clickable", "select" -> role
                "summary" -> "button"
                "listbox" -> "select"
                "combobox" -> if (sourceOptions != null) "select" else "field"
                "textbox", "spinbutton", "searchbox", "field" -> "field"
                else -> continue
            }
            val ref = element.optString("ref")
            if (!ref.matches(refPattern) || !seen.add(ref)) continue
            val where = element.optString("where").ifEmpty {
                if (data.optString("scope") == "viewport") "in_view" else ""
            }
            require(where in positions)
            val target = JSONObject().put("target_ref", ref).put("kind", kind)
                .put("label", clean(element.optString("name"))).put("where", where)
            val states = JSONObject()
            val sourceStates = element.optJSONObject("states")
            for (key in stateNames) {
                val state = sourceStates?.opt(key)
                if (state is Boolean || (key == "checked" || key == "pressed") && state == "mixed") states.put(key, state)
            }
            if (states.length() != 0) target.put("states", states)
            val frame = element.opt("frame") as? String
            if (!frame.isNullOrEmpty()) target.put("frame", frame)
            val value = element.opt("value") as? String
            if (kind == "field" && !masked && value != null) target.put("value", clean(value))
            val options = mutableSetOf<String>()
            if (kind == "select" && !masked && sourceOptions != null) {
                val choices = JSONArray()
                for (j in 0 until sourceOptions.length()) {
                    val option = sourceOptions.getJSONObject(j)
                    if (option.optBoolean("disabled")) continue
                    val optionRef = option.optString("ref")
                    if (!optionRef.matches(refPattern) || !options.add(optionRef)) continue
                    choices.put(JSONObject().put("option_ref", optionRef).put("label", clean(option.optString("name"))))
                    if (choices.length() == 50) break
                }
                target.put("choices", choices)
            }
            all.add(target)
            // Display disabled/read-only and unknown sensitive controls, but never admit them as act targets.
            if (sourceStates?.optBoolean("disabled") != true && sourceStates?.optBoolean("readonly") != true &&
                (!masked || secureKind != null)) targets[ref] = Target(kind, options, secureKind)
        }
        if (from > all.size) throw InvalidOffset()
        val entries = JSONArray()
        // Even 150 selects with 50 Unicode labels each must fit in the signed result.
        // Reserve space for the bounded document header, text and envelope.
        var targetBudget = 720_000
        var end = from
        val limit = from + minOf(150, all.size - from)
        val pageTargets = linkedMapOf<String, Target>()
        while (end < limit) {
            val entry = all[end]
            val size = entry.toString().toByteArray().size + 1
            if (size > targetBudget) break
            targetBudget -= size
            end++
            entries.put(entry)
            val ref = entry.getString("target_ref")
            targets[ref]?.let { pageTargets[ref] = it }
        }
        require(end > from || from == all.size)
        val more = end < all.size
        val document = JSONObject().put("version", 3).put("session_id", session)
            .put("snapshot_ref", publicRef).put("url", data.optString("url"))
            .put("title", clean(data.optString("title"), 500)).put("tab", tab)
            .put("viewport", viewport).put("text", text).put("targets", entries)
            .put("more", more).also { if (more) it.put("next_from", end) }
        return Projection(kitRef, pageTargets, document)
    }

    fun clean(value: String, limit: Int = 160): String {
        val text = value.replace(Regex("[<>\\u0000-\\u001f\\u007f-\\u009f\\u202a-\\u202e\\u2066-\\u2069]"), " ").trim()
        val count = text.codePointCount(0, text.length)
        return text.substring(0, text.offsetByCodePoints(0, minOf(limit, count)))
    }
}
