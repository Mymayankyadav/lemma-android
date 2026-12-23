package io.github.mymayankyadav.lemma.browser

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import io.github.mymayankyadav.lemma.browser.RunningSeat.Box
import org.lemma.browser.shell.PrivateWindowActivity

/** A retained Personal frame ends at the first committed page, never at an arbitrary delay. */
internal class ReturnCover(private val view: View, private val image: Bitmap?, private val ready: () -> Boolean,
                           private val finished: () -> Unit) : Drawable(), ViewTreeObserver.OnPreDrawListener,
    View.OnAttachStateChangeListener {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val start = SystemClock.uptimeMillis()
    private val dp = view.resources.displayMetrics.density
    private val drawing = RunningDrawing(view.context)
    private var done = false
    private var submitted = false
    private val loading = Runnable { if (!done) invalidateSelf() }

    fun mount() {
        view.overlay.add(this)
        view.addOnAttachStateChangeListener(this)
        view.viewTreeObserver.addOnPreDrawListener(this)
        view.postDelayed(loading, 400L)
        view.invalidate()
    }

    override fun onPreDraw(): Boolean {
        if (done || submitted || view.width <= 0 || view.height <= 0) return true
        setBounds(0, 0, view.width, view.height)
        if (ready()) {
            submitted = true
            if (Build.VERSION.SDK_INT >= 29 && view.isHardwareAccelerated)
                view.viewTreeObserver.registerFrameCommitCallback { view.post(::remove) }
            else view.postOnAnimation { view.postOnAnimation(::remove) }
        }
        return true
    }

    fun remove() {
        if (done) return
        done = true
        view.removeCallbacks(loading)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(this)
        view.removeOnAttachStateChangeListener(this)
        view.overlay.remove(this)
        finished()
    }

    override fun onViewAttachedToWindow(v: View) = Unit
    override fun onViewDetachedFromWindow(v: View) = remove()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val rect = RectF(bounds)
        rect.bottom = (rect.bottom - 60f * dp).coerceAtLeast(0f)
        paint.color = drawing.paper
        canvas.drawRect(rect, paint)
        if (image != null && !image.isRecycled) canvas.drawBitmap(image, null, rect, paint)
        if (SystemClock.uptimeMillis() - start >= 400L) {
            paint.color = 0xffffb21a.toInt()
            canvas.drawRoundRect(12f * dp, rect.bottom - 5f * dp, rect.right - 12f * dp,
                rect.bottom - 2.5f * dp, 2f * dp, 2f * dp, paint)
        }
    }
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Finger preview on the browser side. The page stays attached until release commits a handoff. */
internal class PagePull(private val view: View, private val image: Bitmap, private val target: Box) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val outline = Path()
    private val dp = view.resources.displayMetrics.density
    private val drawing = RunningDrawing(view.context)
    private val across = AnimationUtils.loadInterpolator(view.context, R.anim.line_go)
    private val down = AnimationUtils.loadInterpolator(view.context, R.anim.line_fall)
    private var share = 0f
    private var back: ValueAnimator? = null

    init {
        setBounds(0, 0, view.width, view.height)
        view.overlay.add(this)
    }

    fun follow(fraction: Float) {
        share = fraction.coerceIn(0f, 1f)
        invalidateSelf()
    }

    fun returnToPage(done: () -> Unit) {
        val run = ValueAnimator.ofFloat(share, 0f)
        back = run
        run.duration = (share * FlightTiming.PAGE_RETURN.ms).toLong()
        run.interpolator = across
        run.addUpdateListener { follow(it.animatedValue as Float) }
        run.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (back !== animation) return
                back = null
                close()
                done()
            }
        })
        run.start()
    }

    fun close() {
        val old = back
        back = null
        old?.cancel()
        view.overlay.remove(this)
    }

    override fun draw(canvas: Canvas) {
        if (image.isRecycled || share <= 0f) return
        val full = Box(0f, 0f, bounds.width() / dp, bounds.height() / dp - 60f)
        val end = FlightFrame(target, target.h / 2f)
        val motion = FlightTiming.PAGE_MINIMISE
        val now = FlightFrame.page(full).towards(end, motion, share * motion.ms) { key, t ->
            when (key) {
                FlightTiming.Curve.FALL -> down.getInterpolation(t)
                FlightTiming.Curve.GO -> across.getInterpolation(t)
                else -> t
            }
        }
        val box = now.box
        val rect = RectF(box.x, box.y, box.right, box.bottom)
        canvas.save()
        canvas.scale(dp, dp)
        paint.color = drawing.tint
        canvas.drawRect(0f, 0f, full.w, full.h, paint)
        outline.reset()
        outline.addRoundRect(rect, now.radius, now.radius, Path.Direction.CW)
        canvas.clipPath(outline)
        canvas.drawBitmap(image, null, rect, paint)
        paint.color = drawing.ink
        paint.alpha = (now.cover * 255).toInt()
        canvas.drawRect(rect, paint)
        canvas.restore()
    }
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** The Private half of a handoff only ever draws a solid field. It never supplies a picture. */
internal object PrivateFlight : Application.ActivityLifecycleCallbacks {
    private var resumed: Activity? = null
    private var curtain: View? = null
    private var fade: ValueAnimator? = null

    fun cover(activity: Activity): Boolean {
        if (activity !is PrivateWindowActivity || !RunningHooks.enabled(activity)) return false
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!ValueAnimator.areAnimatorsEnabled()) return false
        remove(activity)
        val decor = activity.window.decorView as? ViewGroup ?: return false
        val overlay = View(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setBackgroundColor(RunningDrawing(activity).ring(RunningBrowser.face(RunningBrowser.Private(true), 0L)))
            layout(0, 0, decor.width, decor.height)
        }
        curtain = overlay
        decor.overlay.add(overlay)
        return true
    }

    fun remove(activity: Activity) {
        val old = fade
        fade = null
        old?.cancel()
        curtain?.let { (activity.window.decorView as? ViewGroup)?.overlay?.remove(it) }
        curtain = null
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity !is PrivateWindowActivity || !RunningHooks.enabled(activity)) return
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        resumed = activity
        activity.window.decorView.post {
            if (resumed !== activity || activity.isDestroyed || activity.isFinishing || !cover(activity)) return@post
            val layer = curtain ?: return@post
            val run = ValueAnimator.ofFloat(1f, 0f)
            run.duration = FlightTiming.PRIVATE_IN.parts.first { it.name == "pv.o" }.ms.toLong()
            run.interpolator = LinearInterpolator()
            fade = run
            run.addUpdateListener { layer.alpha = it.animatedValue as Float }
            run.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { if (fade === animation) remove(activity) }
            })
            run.start()
        }
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (activity is PrivateWindowActivity) remove(activity)
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) {
        if (resumed === activity) resumed = null
    }
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/** The kit occupies the entire usable area, but only its existing floating window changes scale. */
internal class MiniFlight(private val view: View) {
    private var clock: ValueAnimator? = null
    private var shown: Box? = null

    fun finish(): Box? {
        val active = clock ?: return null
        val box = shown
        clock = null
        shown = null
        active.removeAllListeners()
        active.cancel()
        view.translationX = 0f
        view.translationY = 0f
        view.scaleX = 1f
        view.scaleY = 1f
        return box
    }

    fun show(start: Box?, end: Box?) {
        finish()
        if (start == null || end == null || end.w <= 0f || end.h <= 0f || !ValueAnimator.areAnimatorsEnabled()) return
        val density = view.resources.displayMetrics.density
        val curve = AnimationUtils.loadInterpolator(view.context, R.anim.line_go)
        val motion = FlightTiming.PAGE_RETURN
        val source = FlightFrame(start, start.h / 2)
        val target = FlightFrame.page(end)
        val animator = ValueAnimator.ofFloat(0f, motion.ms.toFloat())
        clock = animator
        animator.duration = motion.ms.toLong()
        animator.interpolator = LinearInterpolator()
        animator.addUpdateListener {
            val box = source.towards(target, motion, it.animatedValue as Float) { _, p -> curve.getInterpolation(p) }.box
            shown = box
            view.scaleX = box.w / end.w
            view.scaleY = box.h / end.h
            view.translationX = (box.x - end.x * view.scaleX) * density - view.pivotX * (1f - view.scaleX)
            view.translationY = (box.y - end.y * view.scaleY) * density - view.pivotY * (1f - view.scaleY)
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) { if (clock === animation) finish() }
        })
        animator.start()
    }
}
