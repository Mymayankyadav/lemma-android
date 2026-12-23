package io.github.mymayankyadav.lemma.browser

/** Coordinates use the workspace's content area, in dp. Nothing here depends on Android. */
internal object RunningSeat {
    data class Box(val x: Float, val y: Float, val w: Float, val h: Float) {
        val right get() = x + w
        val bottom get() = y + h
        fun contains(px: Float, py: Float) = px in x..right && py in y..bottom
        fun overlaps(other: Box) = x < other.right && right > other.x && y < other.bottom && bottom > other.y
    }
    enum class Side { LEFT, RIGHT }
    data class Position(val side: Side = Side.RIGHT, val edge: Float? = null)
    data class Frame(
        val hasBar: Boolean = true, val open: Boolean = false, val bubble: Boolean = false,
        val web: Boolean = false, val sheet: Boolean = false, val tablet: Boolean = false,
        val bar: Box? = null, val slot: Box? = null, val answer: Box? = null, val keyboard: Float = 0f,
        val places: List<Box?> = emptyList(),
    )

    data class Layout(
        val box: Box, val bar: Box?, val space: Int, val row: Boolean = false,
        val edge: Boolean = false, val tablet: Boolean = false, val keyOnly: Boolean = false,
    )

    fun place(w: Float, h: Float, frame: Frame, position: Position, state: RunningBrowser.Face): Layout? {
        if (w < 48 || h < 48 || frame.sheet || frame.web && !state.task) return null
        val height = (h - frame.keyboard).coerceAtLeast(48f)
        val key = state.key != null
        val full = if (key) 110f else 60f
        val right = position.side == Side.RIGHT
        if (frame.open) {
            val width = when {
                key -> 91f
                state.count >= 10 -> 85f
                state.count >= 2 -> 75f
                else -> 48f
            }
            val slot = frame.slot
            val bar = frame.bar
            val compact = key && slot != null && slot.w < 91f
            val x = slot?.x ?: if (frame.bubble) 76f else 74f
            val y = slot?.y ?: (bar?.bottom ?: height) - if (frame.bubble) 56f else 54f
            return Layout(Box(x, y.coerceIn(0f, height - 48f), if (compact) 48f else width, 48f),
                bar, 0, row = true, keyOnly = compact)
        }
        if (!frame.hasBar) {
            if (!state.task) return null
            val y = frame.answer?.let { it.y - 70 } ?: (height * .45f - 30)
            return Layout(Box(w - 14 - full, y.coerceIn(0f, (height - 60).coerceAtLeast(0f)), full, 60f), null, 0)
        }
        val baseline = height - 114f
        val bar = frame.bar ?: Box(14f, baseline, w - 28f, 60f)
        val today = frame.places.firstOrNull()
        if ((frame.tablet || w >= 900) && today != null) {
            val width = (today.x - 12 - bar.right - 8).coerceAtMost(206f)
            if (width >= full) return Layout(Box(today.x - 12 - width, today.y + (today.h - 56) / 2, width, 56f),
                bar, 0, tablet = true)
        }
        if (position.edge != null && !key) {
            val y = position.edge.coerceIn(30f, (height - 190).coerceAtLeast(30f))
            return Layout(Box(if (right) w - 26 else -34f, y, 60f, 60f), Box(14f, bar.y, w - 28, bar.h), 0, edge = true)
        }
        val space = full.toInt() + 8
        val x = if (right) w - 14 - full else 14f
        val y = (bar.bottom - 60).coerceIn(0f, (height - 60).coerceAtLeast(0f))
        val shorter = Box(if (right) 14f else 14f + space, bar.y, (w - 28 - space).coerceAtLeast(0f), bar.h)
        return Layout(Box(x, y, full, 60f), shorter, space)
    }

    fun restore(distance: Float, velocity: Float, height: Float) = distance >= height * .12f || velocity >= .5f
}
