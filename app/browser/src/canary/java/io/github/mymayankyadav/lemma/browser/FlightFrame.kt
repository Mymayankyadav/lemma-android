package io.github.mymayankyadav.lemma.browser

import io.github.mymayankyadav.lemma.browser.FlightTiming.Curve
import io.github.mymayankyadav.lemma.browser.FlightTiming.Timing
import io.github.mymayankyadav.lemma.browser.RunningSeat.Box
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** The state shown on one frame. No page identity, view, or second browser session is owned by the clock. */
internal data class FlightFrame(
    val box: Box,
    val radius: Float,
    val cover: Float = 1f,
    val stopX: Float = box.right - 30f,
    val stopY: Float = box.y + box.h / 2f,
    val net: Float = 1f,
    val badge: Float = 1f,
    val sign: Float = 1f,
    val key: Float = 1f,
    val colour: Float = 1f,
    val violet: Float = 0f,
    val opacity: Float = 1f,
    val progress: Float = 0f,
) {
    companion object {
        fun button(layout: RunningSeat.Layout, face: RunningBrowser.Face): FlightFrame {
            val b = layout.box
            return FlightFrame(b, b.h / 2f, stopX = b.right - if (layout.row) 24f else 30f,
                net = if (face.status == RunningBrowser.Status.OFFLINE) 0f else 1f,
                badge = if (face.count >= 2) 1f else 0f, key = if (face.key != null) 1f else 0f,
                colour = if (face.task) 1f else 0f)
        }

        fun page(box: Box) = FlightFrame(box, 0f, cover = 0f, stopX = box.right - 42f, stopY = box.bottom - 40f,
            badge = 0f, sign = 0f, key = 0f)

        fun minimise(distance: Float, speed: Float) = distance >= 56f || speed >= .5f

        /** Closed form for a damped unit-mass spring. Fast throws start at the measured velocity. */
        fun spring(ms: Float, speed: Float, distance: Float): Float {
            if (ms <= 0f || distance <= 0f) return 0f
            val t = ms / 1000f
            val omega = sqrt(420f)
            val decay = .9f * omega
            val frequency = omega * sqrt(1f - .9f * .9f)
            val velocity = speed * 1000f / distance
            return (1f - exp(-decay * t) * (cos(frequency * t) +
                (decay - velocity) / frequency * sin(frequency * t))).coerceIn(0f, 1f)
        }
    }

    fun towards(end: FlightFrame, timing: Timing, ms: Float, apply: (Curve, Float) -> Float): FlightFrame {
        if (ms <= 0f) return this
        if (ms >= timing.ms) return end
        fun blend(a: Float, b: Float, part: String): Float {
            if (a == b) return b
            val p = timing.at(part, ms, apply)
            return if (p >= 1f) b else a + (b - a) * p
        }
        val start = box
        val target = end.box
        val page = cover == 0f || end.cover == 0f
        val name = if (page) "page" else "loop"
        val w = blend(start.w, target.w, "$name.w")
        val h = blend(start.h, target.h, "$name.h")
        // Width and height finish on different clocks. Keep both far edges inside the two endpoint bounds.
        val x = blend(start.x, target.x, "$name.x").coerceAtMost(maxOf(start.right, target.right) - w)
        val y = blend(start.y, target.y, "$name.y").coerceAtMost(maxOf(start.bottom, target.bottom) - h)
        val size = Box(x, y, w, h)
        return FlightFrame(size, blend(radius, end.radius, if (page) "page.rt" else "loop.r")
            .coerceIn(0f, minOf(size.w, size.h) / 2f), blend(cover, end.cover, "page.cover"),
            blend(stopX, end.stopX, "stop.x"), blend(stopY, end.stopY, "stop.y"),
            blend(net, end.net, "net"), blend(badge, end.badge, "badge.o"),
            blend(sign, end.sign, "sign.o"), blend(key, end.key, "key.o"),
            blend(colour, end.colour, "gold"), blend(violet, end.violet, "pv.r"),
            blend(opacity, end.opacity, "page.field"), blend(progress, end.progress, "load"))
    }
}
