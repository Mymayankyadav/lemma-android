package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.securefill.MaskedFillTarget
import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveKey
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.ScreenPoint
import org.lemma.browser.agent.ScreenshotRef
import org.lemma.browser.agent.ScrollDirection
import org.lemma.browser.securefill.FillKind
import java.net.URI

/** Strict wire-v3 decoding only. Input is still dispatched through the guarded Kit seat. */
internal object DriveStepsV3 {
    data class Target(val element: ElementRef, val kind: String, val options: Set<String>, val secureKind: String?)
    class UnsupportedStep : IllegalArgumentException("Unsupported step")
    class StaleRef(val ref: String) : IllegalArgumentException("Stale reference")

    private val points = setOf("tap", "drag", "scroll_at")
    private val kinds = setOf("navigate", "click", "fill_text", "secure_fill", "select", "scroll",
        "check", "go", "back", "forward", "reload", "tab_open", "tab_switch", "tab_close",
        "key", "type_focused", "wait") + points

    fun parseBatch(steps: JSONArray, snapshot: (String) -> Target?): List<DriveStep> {
        require(steps.length() in 1..5)
        val items = List(steps.length()) { steps.getJSONObject(it) }
        val names = items.map { WireValues.text(it, "kind") }
        if (names.any { it !in kinds }) throw UnsupportedStep()
        var point = false
        for (kind in names) {
            require(!point || kind in setOf("key", "type_focused", "wait"))
            if (kind in points) point = true
        }
        return items.map { parse(it, snapshot) }
    }

    fun parse(step: JSONObject, snapshot: (String) -> Target?): DriveStep {
        val kind = WireValues.text(step, "kind")
        if (kind !in kinds) throw UnsupportedStep()
        fun fields(vararg required: String, optional: Set<String> = emptySet()) {
            val keys = step.keys().asSequence().toSet()
            val expected = required.toSet() + "kind"
            require(keys.containsAll(expected) && keys.all { it in expected || it in optional })
        }
        fun text(key: String) = WireValues.text(step, key)
        fun bounded(key: String, range: LongRange): Int {
            val value = WireValues.integer(step, key)
            require(value in range)
            return value.toInt()
        }
        fun filling(): String = text("text").also {
            require(it.codePointCount(0, it.length) in 1..300 && it.none { c -> c.isISOControl() })
        }
        fun url(): URI {
            val raw = text("url")
            require(raw.length in 1..2048 && raw.none { it.isISOControl() })
            return URI.create(raw).also {
                require(it.scheme in setOf("http", "https") && !it.host.isNullOrEmpty() && it.userInfo == null)
            }
        }
        fun tab() = text("tab").also { require(it.matches(Regex("t[1-5]"))) }
        fun screenshot() = ScreenshotRef(text("screenshot"))
        fun point(x: String, y: String) = ScreenPoint(bounded(x, 0L..4096), bounded(y, 0L..4096))
        fun target(): Target {
            val ref = text("target_ref")
            require(ref.matches(Regex("e[1-9][0-9]{0,10}")))
            if (step.has("rule_ref")) require(WireValues.opaque(text("rule_ref")))
            val target = snapshot(ref) ?: throw StaleRef(ref)
            require(MaskedFillTarget.allowsCommand(target.secureKind, kind, step.opt("fill_kind") as? String))
            return target
        }
        val rule = setOf("rule_ref")
        return when (kind) {
            "navigate", "click" -> {
                fields("target_ref", optional = rule)
                val t = target()
                require(kind != "navigate" || t.kind == "link")
                DriveStep.Click(t.element)
            }
            "fill_text" -> {
                fields("target_ref", "text", optional = rule)
                val t = target()
                require(t.kind == "field")
                DriveStep.Type(t.element, filling())
            }
            "secure_fill" -> {
                fields("target_ref", "fill_kind")
                val t = target()
                require(t.kind == "field")
                val fillKind = when (text("fill_kind")) {
                    FillKind.CODE.wireName -> FillKind.CODE
                    FillKind.PASSWORD.wireName -> FillKind.PASSWORD
                    else -> throw IllegalArgumentException("Invalid secure fill kind")
                }
                DriveStep.SecureFill(t.element, fillKind)
            }
            "select" -> {
                fields("target_ref", "option_ref", optional = rule)
                val t = target()
                val option = text("option_ref")
                require(t.kind in setOf("field", "select") && option in t.options)
                DriveStep.Select(t.element, ElementRef(t.element.snapshotId, option))
            }
            "check" -> {
                fields("target_ref", "checked")
                val t = target()
                require(t.kind in setOf("checkbox", "radio", "switch"))
                DriveStep.Check(t.element, WireValues.bool(step, "checked"))
            }
            "scroll" -> {
                fields("direction", "viewport_steps")
                val direction = when (text("direction")) {
                    "up" -> ScrollDirection.UP
                    "down" -> ScrollDirection.DOWN
                    else -> throw IllegalArgumentException("Invalid scroll direction")
                }
                DriveStep.Scroll(direction, bounded("viewport_steps", 1L..3))
            }
            "go" -> { fields("url"); DriveStep.Navigate(url()) }
            "back" -> { fields(); DriveStep.Back }
            "forward" -> { fields(); DriveStep.Forward }
            "reload" -> { fields(); DriveStep.Reload }
            "tab_open" -> { fields("url"); DriveStep.OpenTab(url()) }
            "tab_switch" -> { fields("tab"); DriveStep.SwitchTab(tab()) }
            "tab_close" -> { fields("tab"); DriveStep.CloseTab(tab()) }
            "key" -> {
                fields("key", optional = setOf("repeat"))
                val key = requireNotNull(DriveKey.fromWire(text("key")))
                DriveStep.Key(key, if (step.has("repeat")) bounded("repeat", 1L..10) else 1)
            }
            "type_focused" -> { fields("text"); DriveStep.TypeFocused(filling()) }
            "wait" -> { fields("ms"); DriveStep.Wait(bounded("ms", 100L..5000).toLong()) }
            "tap" -> {
                fields("screenshot", "x", "y", "count")
                DriveStep.PointTap(screenshot(), point("x", "y"), bounded("count", 1L..2))
            }
            "drag" -> {
                fields("screenshot", "from_x", "from_y", "to_x", "to_y")
                DriveStep.PointDrag(screenshot(), point("from_x", "from_y"), point("to_x", "to_y"))
            }
            "scroll_at" -> {
                fields("screenshot", "x", "y", "dx", "dy")
                val dx = bounded("dx", -4096L..4096)
                val dy = bounded("dy", -4096L..4096)
                require(dx != 0 || dy != 0)
                DriveStep.PointScroll(screenshot(), point("x", "y"), dx, dy)
            }
            else -> throw UnsupportedStep()
        }
    }
}
