package io.github.mymayankyadav.lemma.browser

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Face
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Key
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Status

/** Draw in content dp. The corner label is part of the same accessible control as the face. */
internal class RunningDrawing(private val context: Context) {
    private val night get() = context.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun colour(day: Int, dark: Int) = Color.BLACK or if (night) dark else day
    val ink get() = colour(0x12312F, 0xF2F6EC)
    val inverse get() = colour(0xF2F6EC, 0x12312F)
    val paper get() = colour(0xFFFFFF, 0x0B2322)
    val tint get() = colour(0xE3EBE1, 0x1F4A46)
    private val green = Color.rgb(18, 49, 47)
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    private fun font(name: String, fallback: Typeface): Typeface {
        val id = context.resources.getIdentifier(name, "font", context.packageName)
        return if (id != 0) context.resources.getFont(id) else fallback
    }
    val display by lazy { font("line_stix_two", Typeface.SERIF) }
    val body by lazy { font("line_anek_latin", Typeface.DEFAULT_BOLD) }
    private val numbers by lazy {
        if (android.os.Build.VERSION.SDK_INT >= 28) Typeface.create(body, 680, false) else body
    }

    fun ring(face: Face) = when (face.status) {
        Status.NEEDS_YOU -> colour(0xC41E4A, 0x8E1737)
        Status.PAUSED -> colour(0xFFB21A, 0x4A3300)
        Status.PRIVATE, Status.PRIVATE_LOCKED -> colour(0x5B3F96, 0x402C6C)
        else -> ink
    }

    fun contrast(face: Face) = when {
        face.isPrivate || face.status == Status.NEEDS_YOU -> Color.WHITE
        face.status == Status.PAUSED -> ink
        else -> inverse
    }

    private fun fill(color: Int): Paint = paint.apply {
        style = Paint.Style.FILL
        this.color = color
        pathEffect = null
    }
    private fun line(color: Int, width: Float) = fill(color).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = width
    }
    private fun Canvas.words(text: String, x: Float, y: Float, size: Float, color: Int,
                             type: Typeface, available: Float = Float.MAX_VALUE) {
        fill(color)
        paint.textSize = size
        paint.typeface = type
        paint.textAlign = Paint.Align.CENTER
        val label = TextUtils.ellipsize(text, paint, available, TextUtils.TruncateAt.END)
        drawText(label.toString(), x, y - (paint.ascent() + paint.descent()) / 2f, paint)
    }

    fun draw(canvas: Canvas, layout: RunningSeat.Layout, face: Face, bubble: Boolean, name: String,
             motion: FlightFrame? = null) = with(canvas) {
        val row = layout.row
        val w = layout.box.w
        val h = layout.box.h
        val radius = h / 2
        val center = if (row) 24f else 30f
        val r = if (row) 19f else 22f
        val sound = face.key == Key.PLAY || face.key == Key.PAUSE
        val rowPage = row && !face.isPrivate && !face.task && !sound
        val background = when {
            motion != null && face.task -> {
                android.animation.ArgbEvaluator().evaluate(motion.colour, ink, ring(face)) as Int
            }
            !rowPage -> ring(face)
            bubble -> colour(0xE0E9DE, 0x1F4A46)
            else -> colour(0x214340, 0xDDE6DB)
        }
        val faceColour = when {
            face.isPrivate -> Color.rgb(205, 184, 242)
            face.task -> Color.WHITE
            sound -> colour(0xE4E8FA, 0x1B2C4D)
            !row -> tint
            bubble -> colour(0xFFFFFF, 0xE3EBE1)
            else -> colour(0xE3EBE1, 0xFFFFFF)
        }
        val offline = face.status == Status.OFFLINE || motion != null && motion.net < 1f
        drawRoundRect(0f, 0f, w, h, radius, radius, fill(if (offline) faceColour else background))
        if (offline) {
            val d = if (row) 1.2f else 1.6f
            val p = line(ink, d * 2)
            val opening = 1f - (motion?.net ?: 0f)
            p.pathEffect = DashPathEffect(floatArrayOf(14.87f - 7.47f * opening, 7.47f * opening), 0f)
            drawRoundRect(d, d, w - d, h - d, radius - d, radius - d, p)
        }
        if (!layout.keyOnly) {
            drawCircle(center, radius, r, fill(faceColour))
            if (!layout.edge) when {
                face.isPrivate -> eye(center, radius)
                sound -> wave(center, radius)
                else -> words(face.letter, center, radius, if (row) 23f else 27f,
                    if (row || face.task) green else ink, display)
            }
        }
        if (layout.edge) return@with
        val keyX = if (layout.keyOnly) center else w - center
        if (motion == null || !face.task) face.key?.let {
            val saved = saveLayerAlpha(null, (255 * (motion?.key ?: 1f)).toInt())
            key(keyX, radius, r, it)
            restoreToCount(saved)
        }
        if (layout.tablet) {
            val remaining = w - if (face.key == null) 68f else 120f
            if (remaining > 8) words(name, 54 + remaining / 2, radius, 16f, contrast(face), body, remaining)
        }
        val sign = face.task || face.status == Status.PRIVATE_LOCKED || offline
        val labelOpacity = (if (sign) motion?.sign else motion?.badge) ?: 1f
        val labelLayer = saveLayerAlpha(null, (labelOpacity * 255).toInt())
        if (!layout.keyOnly) when {
            face.task || face.status == Status.PRIVATE_LOCKED || offline -> {
                val small = row && face.key == null
                val x = if (small) 34f else if (row) 37f else 53f
                val y = if (small) 34f else if (row) 36f else 5f
                val size = if (row) 9f else 13f
                drawCircle(x, y, size, fill(background))
                drawCircle(x, y, size - if (row) 2f else 2.5f, fill(Color.WHITE))
                save()
                translate(x, y)
                if (row) scale(.7f, .7f)
                badge(face.status)
                restore()
            }
            face.count >= 2 && row && !sound ->
                words(face.count.toString(), if (face.count > 9) 61f else 56f, radius, 18f,
                    if (bubble) ink else inverse, numbers)
            face.count >= 2 && !row && !layout.tablet && face.status != Status.LOADING -> {
                drawRoundRect(39.5f, -8.5f, 66.5f, 18.5f, 8f, 8f, fill(background))
                drawRoundRect(42f, -6f, 64f, 16f, 6f, 6f, fill(paper))
                words(face.count.toString(), 53f, 5f, 16f, ink, numbers)
            }
        }
        restoreToCount(labelLayer)
        if (face.status == Status.LOADING) {
            val inset = if (row) 2.5f else 4f
            drawRoundRect(inset, inset, w - inset, h - inset, radius - inset, radius - inset,
                line(colour(0xFFB21A, 0x5B3F96), if (row) 2f else 2.5f))
        }
    }

    fun stop(canvas: Canvas, x: Float, y: Float, row: Boolean) = with(canvas) {
        drawCircle(x, y, 24f, fill(colour(0xFFB21A, 0x4A3300)))
        key(x, y, if (row) 19f else 22f, Key.STOP)
    }

    private fun Canvas.key(x: Float, y: Float, r: Float, key: Key) {
        drawCircle(x, y, r, fill(Color.WHITE))
        when (key) {
            Key.STOP -> drawRoundRect(x - 11, y - 11, x + 11, y + 11, 4f, 4f, fill(Color.rgb(196, 30, 74)))
            Key.PAUSE -> for (i in listOf(-5f, 5f)) drawLine(x + i, y - 8, x + i, y + 8, line(green, 5f))
            Key.PLAY -> {
                path.reset()
                path.moveTo(x - 7, y - 11)
                path.lineTo(x + 11, y)
                path.lineTo(x - 7, y + 11)
                path.close()
                drawPath(path, fill(green))
            }
        }
    }

    private fun Canvas.eye(x: Float, y: Float) {
        val p = line(Color.rgb(64, 44, 108), 2.2f)
        path.reset()
        path.moveTo(x - 13, y)
        path.quadTo(x, y - 16, x + 13, y)
        path.quadTo(x, y + 16, x - 13, y)
        drawPath(path, p)
        drawCircle(x, y, 3.5f, p)
        drawLine(x - 11, y - 11, x + 11, y + 11, p)
    }

    private fun Canvas.wave(x: Float, y: Float) {
        val p = line(colour(0x2F3FA8, 0xA9B6FF), 2.8f)
        for ((index, d) in listOf(3f, 7f, 11f, 5f, 8f).withIndex()) {
            val x1 = x + (index - 2) * 5f
            drawLine(x1, y - d, x1, y + d, p)
        }
    }

    private fun Canvas.badge(status: Status) {
        val p = line(green, 1.8f)
        when (status) {
            Status.PRIVATE_LOCKED -> {
                drawRoundRect(-5f, -1f, 5f, 6f, 1.5f, 1.5f, p)
                drawArc(RectF(-3.5f, -6f, 3.5f, 3.5f), 180f, 180f, false, p)
            }
            Status.PAUSED -> for (x in listOf(-3f, 3f)) drawLine(x, -5f, x, 5f, line(green, 3f))
            Status.OFFLINE -> {
                for (r in listOf(5f, 9f)) drawArc(RectF(-r, 4 - r, r, 4 + r), 225f, 90f, false, p)
                drawLine(-6f, -6f, 6f, 6f, p)
            }
            Status.NEEDS_YOU -> {
                for (i in 0..3) drawLine(-4f + 3 * i, if (i == 1) -7f else -5f, -4f + 3 * i, 2f, p)
                drawArc(RectF(-5f, -3f, 5f, 7f), 0f, 180f, false, p)
                drawLine(-5f, 3f, -7f, -1f, p)
            }
            else -> Unit
        }
    }
}
