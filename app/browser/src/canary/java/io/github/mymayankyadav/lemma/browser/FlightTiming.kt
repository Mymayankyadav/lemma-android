package io.github.mymayankyadav.lemma.browser

/** Timings for the native window transition. Each independently timed part shares the same clock. */
internal object FlightTiming {
    enum class Curve { EVEN, FALL, GO, LEAVE, LINE, RISE }
    data class Part(val name: String, val start: Int, val ms: Int, val curve: Curve)
    data class Timing(val name: String, val ms: Int, val parts: List<Part>) {
        /** The browser takes over once the field is full. Any remaining progress belongs to the page. */
        val handoffMs = when (name) {
            "page.open" -> parts.first { it.name == "page.*" }.let { it.start + it.ms }
            "private.in" -> parts.first { it.name == "pv.h" }.start
            else -> ms
        }
        fun clockMs(offset: Float, animate: Boolean): Long =
            if (!animate || offset >= 1f) 0L
            else (handoffMs * (1f - offset.coerceAtLeast(0f))).toLong().coerceAtLeast(1L)

        fun at(property: String, elapsed: Float, apply: (Curve, Float) -> Float): Float {
            val group = property.substringBefore('.') + ".*"
            val part = parts.first { it.name == property || it.name == group || it.name == "*" }
            if (elapsed < part.start) return 0f
            if (elapsed >= part.start + part.ms) return 1f
            return apply(part.curve, (elapsed - part.start) / part.ms)
        }
    }

    val PAGE_MINIMISE = Timing("page.minimise", 440, listOf(
        Part("loop.x", 0, 340, Curve.GO),
        Part("loop.w", 0, 320, Curve.GO),
        Part("loop.h", 0, 320, Curve.GO),
        Part("loop.y", 0, 360, Curve.FALL),
        Part("loop.r", 0, 220, Curve.GO),
        Part("page.x", 0, 340, Curve.GO),
        Part("page.w", 0, 320, Curve.GO),
        Part("page.h", 0, 320, Curve.GO),
        Part("page.y", 0, 360, Curve.FALL),
        Part("page.rt", 0, 220, Curve.GO),
        Part("page.cover", 150, 120, Curve.EVEN),
        Part("badge.o", 0, 60, Curve.EVEN),
        Part("sign.*", 260, 160, Curve.RISE),
        Part("key.o", 220, 120, Curve.EVEN),
        Part("stop.*", 0, 320, Curve.GO),
        Part("gold", 0, 0, Curve.EVEN),
        Part("*", 0, 240, Curve.GO),
    ))
    val PAGE_RETURN = Timing("page.return", 360, listOf(
        Part("loop.x", 0, 300, Curve.GO),
        Part("loop.y", 0, 300, Curve.GO),
        Part("loop.w", 0, 320, Curve.GO),
        Part("loop.h", 0, 320, Curve.GO),
        Part("loop.r", 60, 240, Curve.GO),
        Part("page.x", 0, 300, Curve.GO),
        Part("page.y", 0, 300, Curve.GO),
        Part("page.w", 0, 320, Curve.GO),
        Part("page.h", 0, 320, Curve.GO),
        Part("page.rt", 60, 240, Curve.GO),
        Part("page.cover", 0, 100, Curve.EVEN),
        Part("badge.o", 0, 120, Curve.EVEN),
        Part("stop.*", 0, 300, Curve.GO),
        Part("*", 0, 240, Curve.GO),
    ))
    val PAGE_HOME = Timing("page.home", 340, listOf(
        Part("page.cover", 60, 150, Curve.EVEN),
        Part("loop.*", 0, 320, Curve.GO),
        Part("page.*", 0, 320, Curve.GO),
        Part("badge.o", 0, 80, Curve.EVEN),
        Part("*", 0, 240, Curve.GO),
    ))
    val PAGE_OPEN = Timing("page.open", 1040, listOf(
        Part("page.cover", 80, 160, Curve.EVEN),
        Part("loop.*", 0, 300, Curve.GO),
        Part("page.*", 0, 300, Curve.GO),
        Part("badge.*", 160, 140, Curve.RISE),
        Part("load", 140, 900, Curve.GO),
        Part("*", 0, 240, Curve.GO),
    ))
    val BUTTON_PUT = Timing("button.put", 340, listOf(
        Part("loop.*", 0, 220, Curve.LEAVE),
        Part("page.*", 0, 220, Curve.LEAVE),
        Part("badge.o", 0, 80, Curve.EVEN),
        Part("*", 0, 200, Curve.GO),
    ))
    val BUTTON_BACK = Timing("button.back", 340, listOf(
        Part("loop.*", 60, 260, Curve.RISE),
        Part("page.*", 60, 260, Curve.RISE),
        Part("badge.o", 220, 120, Curve.EVEN),
        Part("*", 0, 220, Curve.GO),
    ))
    val BUTTON_MOVE = Timing("button.move", 260, listOf(
        Part("loop.*", 0, 260, Curve.RISE),
        Part("page.*", 0, 260, Curve.RISE),
        Part("badge.*", 0, 260, Curve.RISE),
        Part("stop.*", 0, 260, Curve.RISE),
        Part("*", 0, 220, Curve.GO),
    ))
    val BUTTON_LIFT = Timing("button.lift", 160, listOf(
        Part("*", 0, 160, Curve.RISE),
    ))
    val BUTTON_KEY = Timing("button.key", 380, listOf(
        Part("stop.*", 0, 0, Curve.EVEN),
        Part("gold", 0, 200, Curve.LINE),
        Part("sign.*", 0, 100, Curve.EVEN),
        Part("loop.*", 90, 240, Curve.GO),
        Part("page.*", 90, 240, Curve.GO),
        Part("badge.o", 260, 120, Curve.EVEN),
        Part("badge.*", 90, 240, Curve.GO),
        Part("key.o", 0, 120, Curve.EVEN),
        Part("*", 0, 220, Curve.GO),
    ))
    val PRIVATE_IN = Timing("private.in", 490, listOf(
        Part("pv.r", 40, 280, Curve.GO),
        Part("pv.h", 340, 0, Curve.EVEN),
        Part("pv.o", 340, 150, Curve.EVEN),
        Part("*", 0, 200, Curve.GO),
    ))
    val PRIVATE_OUT = Timing("private.out", 360, listOf(
        Part("pv.r", 70, 260, Curve.LINE),
        Part("*", 0, 200, Curve.GO),
    ))
    val NET_CLOSES = Timing("net.closes", 420, listOf(
        Part("net", 0, 320, Curve.LINE),
        Part("sign.*", 200, 120, Curve.EVEN),
        Part("badge.o", 300, 120, Curve.EVEN),
        Part("*", 0, 200, Curve.GO),
    ))
    val NET_GONE = Timing("net.gone", 280, listOf(
        Part("net", 0, 240, Curve.LINE),
        Part("badge.o", 0, 80, Curve.EVEN),
        Part("sign.*", 120, 160, Curve.RISE),
        Part("*", 0, 200, Curve.GO),
    ))
    val PLACE_WEB = Timing("place.web", 300, listOf(
        Part("badge.o", 0, 50, Curve.EVEN),
        Part("badge.*", 60, 0, Curve.EVEN),
        Part("page.field", 90, 120, Curve.EVEN),
        Part("loop.*", 0, 300, Curve.GO),
        Part("page.*", 0, 300, Curve.GO),
        Part("*", 0, 200, Curve.GO),
    ))
}
