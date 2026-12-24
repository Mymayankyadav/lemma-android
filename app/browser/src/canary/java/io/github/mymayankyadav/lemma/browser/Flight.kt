package io.github.mymayankyadav.lemma.browser

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import io.github.mymayankyadav.lemma.browser.FlightTiming.Curve
import io.github.mymayankyadav.lemma.browser.FlightTiming.Timing
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Face
import io.github.mymayankyadav.lemma.browser.RunningSeat.Box
import io.github.mymayankyadav.lemma.browser.RunningSeat.Layout
import kotlin.math.hypot

/** One clock for the current handoff, including a reversal while another one is running. */
internal class Flight(
    private val parent: FrameLayout,
    private val drawing: RunningDrawing,
    private val present: (FlightFrame?) -> Unit,
) {
    private val context = parent.context
    private val dp = parent.resources.displayMetrics.density
    private val curves = Curve.entries.associateWith { key ->
        AnimationUtils.loadInterpolator(context, when (key) {
            Curve.GO -> R.anim.line_go
            Curve.FALL -> R.anim.line_fall
            Curve.RISE -> R.anim.line_rise
            Curve.LEAVE -> R.anim.line_leave
            Curve.LINE -> R.anim.line_line
            Curve.EVEN -> R.anim.line_even
        })
    }
    private fun apply(key: Curve, share: Float) = curves.getValue(key).getInterpolation(share)
    private var clock: ValueAnimator? = null
    private var frame: FlightFrame? = null
    private var origin: FlightFrame? = null
    private var destination: FlightFrame? = null
    private var finish: (() -> Unit)? = null
    private var fromTouch = false
    private var returning = false
    var leaving = false
        private set
    private var privateWindow = false
    private var pageBox: Box? = null
    private var waiting: Layout? = null
    private var face: Face? = null
    private var previous: Face? = null
    private var name: String = ""
    private var bubble = false
    private val outline = Path()
    private val stroke = Path()
    private val length = PathMeasure()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val still get() = !ValueAnimator.areAnimatorsEnabled()
    val busy get() = frame != null
    val outstanding get() = returning && busy && !leaving

    private val page = ImageView(context).apply {
        pivotX = 0f
        pivotY = 0f
        scaleType = ImageView.ScaleType.FIT_XY
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.INVISIBLE
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val corner = (frame?.radius ?: 0f) * dp / minOf(view.scaleX, view.scaleY).coerceAtLeast(.001f)
                outline.setRoundRect(0, 0, view.width, view.height, corner)
            }
        }
    }
    private val surface = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            val current = frame ?: return
            canvas.save()
            canvas.scale(dp, dp)
            drawTransition(canvas, current)
            canvas.restore()
        }
    }

    init {
        surface.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        parent.addView(page, FrameLayout.LayoutParams(-1, -1))
        parent.addView(surface, FrameLayout.LayoutParams(-1, -1))
    }

    fun bind(layout: Layout, state: Face, words: String, inBubble: Boolean, pageBounds: Box,
             picture: Bitmap? = null) {
        waiting = layout
        previous = face
        face = state
        privateWindow = state.isPrivate
        name = words
        bubble = inBubble
        pageBox = pageBounds
        val image = picture?.takeUnless { it.isRecycled || state.isPrivate || state.task }
        page.setImageBitmap(image)
        page.setBackgroundColor(if (state.isPrivate) drawing.ring(state) else drawing.paper)
    }

    private fun button() = FlightFrame.button(checkNotNull(waiting), checkNotNull(face))
    private fun full() = FlightFrame.page(checkNotNull(pageBox))

    fun minimise(share: Float = 0f) {
        returning = false
        val start = full()
        val stop = button()
        val timing = FlightTiming.PAGE_MINIMISE
        val offset = share.coerceIn(0f, 1f)
        val first = start.towards(stop, timing, timing.ms * offset, ::apply)
        fly(timing, first, stop, offset = offset, action = RunningHost::atRest)
    }

    fun restore(action: () -> Unit) {
        returning = true
        parent.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        fly(FlightTiming.PAGE_RETURN, button(), full(), action = action)
    }

    fun home(field: Box) {
        returning = false
        fly(FlightTiming.PAGE_HOME, full(), FlightFrame(field, field.h / 2f, opacity = 0f), action = RunningHost::atRest)
    }

    fun open(box: Box, action: () -> Unit) {
        returning = true
        fly(FlightTiming.PAGE_OPEN, FlightFrame(box, box.h / 2f, opacity = 0f), full().copy(progress = 1f),
            action = action)
    }

    fun privateChange(enter: Boolean, action: (() -> Unit)? = null) {
        returning = enter
        val small = button()
        val large = small.copy(violet = 1f)
        if (enter) parent.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (enter) fly(FlightTiming.PRIVATE_IN, small, large, action = action)
        else fly(FlightTiming.PRIVATE_OUT, large, small)
    }

    fun web(field: Box, intoWeb: Boolean) {
        val small = button()
        val large = FlightFrame(field, field.h / 2f, opacity = 0f)
        if (intoWeb) fly(FlightTiming.PLACE_WEB, small, large)
        else fly(FlightTiming.PLACE_WEB, large, small)
    }

    fun put(web: Box, away: Boolean) {
        val seat = button()
        val dot = FlightFrame(Box(web.x + web.w / 2f - 4, web.y + web.h / 2f - 4, 8f, 8f), 4f,
            opacity = 0f, badge = 0f)
        if (away) {
            parent.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            fly(FlightTiming.BUTTON_PUT, seat, dot)
        } else fly(FlightTiming.BUTTON_BACK, dot, seat)
    }

    fun move(old: Layout, oldFace: Face) {
        val target = button()
        val start = FlightFrame.button(old, oldFace)
        val timing = when {
            oldFace.task && face?.task != true -> FlightTiming.BUTTON_KEY
            start.net < target.net -> FlightTiming.NET_CLOSES
            start.net > target.net -> FlightTiming.NET_GONE
            else -> FlightTiming.BUTTON_MOVE
        }
        fly(timing, start, target)
    }

    fun lift() {
        val current = button()
        val b = current.box
        fly(FlightTiming.BUTTON_LIFT, current, current.copy(box =
            Box(b.x - b.w * .025f, b.y - b.h * .025f, b.w * 1.05f, b.h * 1.05f)), retain = true)
    }

    /** A direct manipulation changes a picture only. The owner of the activity changes on release. */
    fun follow(share: Float) {
        if (still || waiting == null || privateWindow) return
        if (!fromTouch) {
            stopClock()
            origin = frame ?: button()
            destination = full()
            fromTouch = true
        }
        val timing = FlightTiming.PAGE_RETURN
        draw(checkNotNull(origin).towards(checkNotNull(destination), timing, share.coerceIn(0f, 1f) * timing.ms, ::apply))
    }

    fun release(speed: Float, commit: Boolean, action: () -> Unit) {
        fromTouch = false
        if (privateWindow) {
            if (commit) privateChange(true, action) else cancel()
            return
        }
        if (commit) {
            returning = true
            parent.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            fly(FlightTiming.PAGE_RETURN, button(), full(), speed = speed, action = action)
        } else {
            returning = false
            fly(FlightTiming.PAGE_MINIMISE, frame ?: button(), button(), speed = -speed)
        }
    }

    fun reverse() {
        returning = false
        val source = origin
        if (privateWindow) privateChange(false)
        else if (source?.opacity == 0f) fly(FlightTiming.PAGE_HOME, full(), source)
        else minimise()
    }

    fun settle() {
        val action = finish
        stopClock()
        clear()
        action?.invoke()
    }

    fun cancel() {
        stopClock()
        clear()
    }

    private fun stopClock() {
        finish = null
        clock?.run { removeAllListeners(); removeAllUpdateListeners(); cancel() }
        clock = null
    }

    private fun clear() {
        frame = null
        leaving = false
        fromTouch = false
        returning = false
        page.visibility = View.INVISIBLE
        page.setImageDrawable(null)
        surface.invalidate()
        present(null)
    }

    private fun fly(timing: Timing, begin: FlightFrame, end: FlightFrame, speed: Float = 0f,
                    offset: Float = 0f, retain: Boolean = false, action: (() -> Unit)? = null) {
        val start = frame ?: begin
        stopClock()
        fromTouch = false
        val time = timing.clockMs(offset, !still && parent.isAttachedToWindow && parent.width > 0 && parent.height > 0)
        if (time == 0L) {
            clear()
            action?.invoke()
            return
        }
        origin = start
        destination = end
        finish = action
        val distance = hypot(start.box.x - end.box.x, start.box.y - end.box.y).coerceAtLeast(1f)
        val duration = timing.handoffMs
        val animator = ValueAnimator.ofFloat(0f, 1f)
        clock = animator
        animator.duration = time
        animator.interpolator = LinearInterpolator()
        draw(start)
        animator.addUpdateListener {
            val fraction = it.animatedFraction
            val part = if (speed >= .5f) FlightFrame.spring(fraction * time, speed, distance) else fraction
            draw(start.towards(end, timing, duration * part, ::apply))
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (clock !== animation) return
                clock = null
                finish = null
                if (action != null && returning) {
                    // Keep the final frame until the receiving window is visible, including a solid Private cover.
                    leaving = true
                    draw(start.towards(end, timing, duration.toFloat(), ::apply))
                    action()
                } else {
                    if (retain) draw(end) else clear()
                    action?.invoke()
                }
            }
        })
        animator.start()
    }

    private fun draw(value: FlightFrame) {
        frame = value
        val b = value.box
        if (privateWindow || value.cover >= 1f) page.visibility = View.INVISIBLE else {
            page.visibility = View.VISIBLE
            page.translationX = b.x * dp
            page.translationY = b.y * dp
            page.scaleX = b.w * dp / parent.width.coerceAtLeast(1)
            page.scaleY = b.h * dp / parent.height.coerceAtLeast(1)
            page.alpha = (1f - value.cover) * value.opacity
            page.invalidateOutline()
        }
        surface.invalidate()
        present(value)
    }

    private fun drawTransition(canvas: Canvas, current: FlightFrame) {
        val layout = waiting ?: return
        val state = face ?: return
        val box = current.box
        val cx = box.x + box.w / 2
        val cy = box.y + box.h / 2
        if (privateWindow && current.violet > 0f) {
            val w = surface.width / dp
            val h = surface.height / dp
            val radius = hypot(maxOf(cx, w - cx), maxOf(cy, h - cy))
            paint.style = Paint.Style.FILL
            paint.color = drawing.ring(state)
            canvas.drawCircle(cx, cy, current.violet * radius, paint)
            return
        }
        val alpha = (255 * current.cover * current.opacity).toInt().coerceIn(0, 255)
        if (alpha > 0) {
            val save = canvas.saveLayerAlpha(box.x - 12, box.y - 12, box.right + 12, box.bottom + 12, alpha)
            canvas.translate(box.x, box.y)
            val old = previous
            val base = if (old?.task == true && !state.task && current.colour > 0f) old else state
            val width = layout.box.w
            val height = layout.box.h
            canvas.scale(box.w / width, box.h / height)
            drawing.draw(canvas, layout, base, bubble, name, current)
            canvas.restoreToCount(save)
        }
        if (state.task) drawing.stop(canvas, current.stopX, current.stopY, layout.row)
        if (current.progress in .001f..1f) {
            val p = RectF(box.x + 4, box.bottom - 56, box.right - 4, box.bottom - 4)
            outline.reset()
            outline.addRoundRect(p, 26f, 26f, Path.Direction.CW)
            length.setPath(outline, true)
            stroke.reset()
            length.getSegment(0f, length.length * current.progress, stroke, true)
            paint.color = 0xffffb21a.toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.5f
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawPath(stroke, paint)
        }
    }
}
