package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Key
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Personal
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Private
import io.github.mymayankyadav.lemma.browser.RunningSeat.Box
import io.github.mymayankyadav.lemma.browser.RunningSeat.Side
import io.github.mymayankyadav.lemma.browser.mini.PersonalBrowserSession
import io.github.mymayankyadav.lemma.browser.mini.RunningLayer
import org.json.JSONObject
import java.util.function.Consumer
import kotlin.math.hypot
import kotlin.math.roundToInt

/** A transparent sibling of the workspace. Only the page control, its key and an open card eat touches. */
internal class RunningButton(private val activity: Activity, private val seat: Consumer<JSONObject>) :
    FrameLayout(activity), RunningLayer {
    private val density = resources.displayMetrics.density
    private val drawing = RunningDrawing(activity)
    private val prefs = activity.getSharedPreferences("lemma.page.button", Context.MODE_PRIVATE)
    private val screenWidth get() = width / density
    private val screenHeight get() = height / density
    private fun px(dp: Float) = (density * dp).roundToInt()
    private var position = RunningSeat.Position(if (prefs.getBoolean("left", false)) Side.LEFT else Side.RIGHT,
        prefs.getFloat("edge", -1f).takeIf { it >= 0f })
    private var frame = RunningSeat.Frame()
    private var place: RunningSeat.Layout? = null
    private var face: RunningBrowser.Face? = null
    private var lastSeat = ""
    private val flight = Flight(this, drawing, ::positionFrame)
    private var webField: Box? = null
    private var openedFrom: Box? = null
    private var fieldAt = 0L
    private var arrive = false
    private var recentLayout: RunningSeat.Layout? = null
    private var wasAway = false
    private var wasWeb = false
    private var dragUp = false
    private var startFlight = false
    private val open = View(activity)
    private val key = View(activity)
    private val shade = View(activity)
    private val card = ScrollView(activity)
    private val line = LinearLayout(activity)
    private var playback: AutoCloseable? = null
    private val subscription: AutoCloseable
    private var closed = false
    private var previously: RunningBrowser.Page? = null
    private var downX = 0f
    private var downY = 0f
    private var held = false
    private var moving = false
    private var travelX = 0f
    private var travelY = 0f
    private var tracker: VelocityTracker? = null
    private var pending: Notice? = null
    private data class Notice(val text: String, val at: Long, val action: String?, val run: (() -> Unit)?)
    private val hideLine = Runnable { line.visibility = GONE }
    private val hold = Runnable {
        if (!moving && place?.row == false && open.isPressed) {
            held = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (face?.task != true) flight.lift()
            showCard()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (closed || RunningBrowser.waiting !is Personal) return
            if (isShown && hasWindowFocus()) {
                RunningHost.refresh(activity)
                val page = RunningBrowser.waiting as? Personal ?: return
                if (RunningBrowser.face(page, SystemClock.uptimeMillis()) != face) redraw()
            }
            removeCallbacks(this)
            postDelayed(this, 1000L)
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        for (child in listOf(open, key, line, shade, card)) {
            child.visibility = GONE
            child.filterTouchesWhenObscured = true
            addView(child)
        }
        line.gravity = Gravity.CENTER_VERTICAL
        line.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        open.isFocusable = true
        open.setOnClickListener { restore() }
        open.setOnTouchListener { _, event -> touch(event) }
        open.accessibilityDelegate = PageActions()
        key.isFocusable = true
        key.setOnClickListener { pressKey() }
        key.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) view.performClick()
            true
        }
        shade.setOnClickListener { dismissCard() }
        subscription = RunningBrowser.observe(::changed)
    }

    override fun view(): View = this

    override fun frame(bounds: JSONObject) {
        fun JSONObject.box(name: String): Box? {
            val value = optJSONObject(name) ?: return null
            fun field(key: String) = value.optDouble(key).toFloat()
            val box = Box(field("x"), field("y"), field("w"), field("h"))
            return box.takeIf { it.x in -8192f..8192f && it.y in -8192f..8192f &&
                it.w in 1f..8192f && it.h in 1f..8192f }
        }
        webField = bounds.box("webField")
        bounds.box("openPage")?.let {
            openedFrom = it
            fieldAt = SystemClock.uptimeMillis()
        }
        val places = bounds.optJSONObject("places")
        val next = RunningSeat.Frame(bounds.optBoolean("hasBar", true), bounds.optBoolean("open"),
            bounds.optBoolean("bubble"), bounds.optBoolean("web"), bounds.optBoolean("sheet"),
            bounds.optBoolean("tablet"), bounds.box("bar"), bounds.box("slot"), bounds.box("answer"),
            bounds.optDouble("keyboard", 0.0).toFloat().takeIf { it in 0f..8192f } ?: 0f,
            listOf("today", "tutor", "life", "web").map { places?.box(it) })
        if (frame == next) return
        frame = next
        if (next.open || next.sheet) {
            dismissCard()
            line.visibility = GONE
            resetFinger()
        }
        redraw()
    }

    private fun changed() {
        val page = RunningBrowser.waiting
        val old = previously
        previously = page
        if (page == null) {
            arrive = false
            if (!flight.leaving) flight.cancel()
        } else if (RunningHost.handingOff()) arrive = true
        if (page !is Personal || RunningBrowser.putAway) {
            playback?.close()
            playback = null
            removeCallbacks(poll)
        } else {
            if (playback == null) playback = PersonalBrowserSession.activeRegistry()?.observePlayback {
                post { if (!closed) RunningHost.refresh(activity) }
            }
            removeCallbacks(poll)
            postDelayed(poll, 1000L)
        }
        if (page == null || page is Private || page is Personal && (old !is Personal || old.id != page.id || old.taskName != page.taskName)) {
            pending = null
            line.visibility = GONE
            dismissCard()
        }
        if (page is Personal && page.taskName != null && (old as? Personal)?.taskName != page.taskName) {
            notice(if (page.needsOwner) "Claude waits for you on the page." else "Claude is paused while you are here.")
        } else if (page is Private && page.locked && !lockHint) {
            notice("Your private pages are locked.")
            lockHint = true
        }
        redraw()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (oldw > 0 && oldh > 0 && (oldw != w || oldh != h)) flight.settle()
        dismissCard()
        redraw()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            flight.cancel()
            if (!arrive) RunningHost.atRest()
            resetFinger()
        } else if (startFlight) post { if (!closed) redraw() }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && startFlight) post { if (!closed) redraw() }
        if (!isVisible) {
            flight.cancel()
            resetFinger()
        }
    }

    private fun position(view: View, x: Float, y: Float, w: Float, h: Float) {
        val params = LayoutParams(px(w), px(h), Gravity.TOP or Gravity.LEFT)
        params.leftMargin = px(x)
        params.topMargin = px(y)
        view.layoutParams = params
        view.visibility = VISIBLE
    }

    private fun redraw() {
        if (closed || width == 0 || height == 0) return
        val page = RunningBrowser.waiting
        val previousLayout = place
        val oldFace = face
        val state = page?.let { RunningBrowser.face(it, SystemClock.uptimeMillis()) }
        face = state
        val layout = if (state == null || RunningBrowser.putAway) null else
            RunningSeat.place(screenWidth, screenHeight, frame, position, state)
        place = layout
        // The count of Private tabs never crosses the process boundary. A disc reserves just one seat.
        val pages = when {
            state == null -> 0
            RunningBrowser.putAway -> 1
            layout == null || layout.edge || layout.tablet -> 0
            state.isPrivate -> 1
            page is Personal -> page.count.coerceIn(1, 99)
            else -> 1
        }
        val message = JSONObject().put("side", if (position.side == Side.LEFT) "left" else "right")
            .put("size", state?.size ?: "disc").put("pages", pages).put("putAway", RunningBrowser.putAway)
        if (message.toString() != lastSeat) {
            lastSeat = message.toString()
            seat.accept(message)
        }
        invalidate()
        if (Build.VERSION.SDK_INT >= 29) systemGestureExclusionRects = emptyList()
        if (layout == null || state == null) {
            resetFinger()
            open.visibility = GONE
            key.visibility = GONE
            dismissCard()
        } else {
            val box = layout.box
            val above = if (layout.row) 0f else 8f
            val x = if (layout.edge) box.x.coerceIn(0f, screenWidth - 48) else box.x
            open.contentDescription = state.words
            if (layout.keyOnly) open.visibility = GONE else {
                val width = when {
                    layout.edge -> 48f
                    state.key != null -> (box.w - 48f).coerceAtLeast(48f)
                    else -> box.w
                }
                position(open, x, box.y - above, width, box.h + above)
            }
            if (state.key == null) key.visibility = GONE else {
                key.contentDescription = if (layout.keyOnly && state.task && page is Personal)
                    "Stop, ${page.taskName}" else state.key.words
                val center = if (layout.row) 24f else 30f
                position(key, box.right - center - 24f, box.y + (box.h - 48f) / 2f, 48f, 48f)
            }
            if (layout.edge && Build.VERSION.SDK_INT >= 29)
                systemGestureExclusionRects = listOf(Rect(px(x), px(box.y), px(x + 48), px(box.bottom)))
        }
        if (card.visibility == VISIBLE) key.visibility = GONE
        if (state != null) moveControl(previousLayout, oldFace, layout, state)
        showNotice()
    }

    private fun bounds(): Box {
        val bottom = frame.bar?.y ?: screenHeight - 114f
        return Box(0f, 0f, screenWidth, bottom.coerceIn(48f, screenHeight.coerceAtLeast(48f)))
    }

    private fun moveControl(old: RunningSeat.Layout?, before: RunningBrowser.Face?,
                            layout: RunningSeat.Layout?, state: RunningBrowser.Face) {
        val web = frame.places.getOrNull(3)
        val field = webField ?: web
        val current = layout ?: old ?: recentLayout ?: RunningSeat.place(screenWidth, screenHeight,
            RunningSeat.Frame(), position, state) ?: return
        val active = RunningBrowser.waiting
        if (layout != null) recentLayout = layout
        if (arrive && (!isShown || windowVisibility != VISIBLE)) {
            startFlight = true
            return
        }
        if (frame.sheet || closed) {
            flight.cancel()
            return
        }
        val relayout = old?.box != layout?.box || before?.status != state.status
        if (!arrive && !relayout && wasAway == RunningBrowser.putAway && wasWeb == frame.web) return
        flight.bind(current, state, (active as? Personal)?.site ?: "Private pages",
            frame.bubble, bounds(), RunningHost.picture())
        when {
            arrive -> {
                arrive = false
                startFlight = false
                val start = RunningHost.beginFlight()
                val full = start.source
                if (full != null) flight.bind(current, state, (active as? Personal)?.site.orEmpty(), frame.bubble, full)
                when {
                    state.isPrivate -> flight.privateChange(false)
                    frame.web && !state.task && field != null -> flight.home(field)
                    layout != null -> flight.minimise(start.share)
                    else -> RunningHost.atRest()
                }
            }
            wasAway != RunningBrowser.putAway && web != null -> flight.put(web, RunningBrowser.putAway)
            wasWeb != frame.web && field != null && !state.task -> flight.web(field, frame.web)
            old != null && layout != null && before != null && !moving && !flight.outstanding ->
                flight.move(old, before)
        }
        wasWeb = frame.web
        wasAway = RunningBrowser.putAway
    }

    /** Move the existing accessible controls without remeasuring the browser or the workspace. */
    private fun positionFrame(shot: FlightFrame?) {
        if (shot != null && place != null) {
            val current = checkNotNull(place)
            open.translationX = px(shot.box.x - current.box.x).toFloat()
            open.translationY = px(shot.box.y - current.box.y).toFloat()
            key.translationX = px(shot.stopX - current.box.right + if (current.row) 24f else 30f).toFloat()
            key.translationY = px(shot.stopY - current.box.y - current.box.h / 2f).toFloat()
        } else {
            open.translationX = 0f
            open.translationY = 0f
            key.translationX = 0f
            key.translationY = 0f
        }
        invalidate()
    }

    fun personalSeat(): Box? {
        if (width < px(48f) || height < px(48f)) return null
        return RunningSeat.place(screenWidth, screenHeight, frame.copy(web = false, open = false,
            keyboard = 0f, sheet = false), position, RunningBrowser.Face(RunningBrowser.Status.PAGE, ""))?.box
    }

    fun startPage(action: () -> Boolean): Boolean {
        if (face?.task == true || face?.isPrivate == true || flight.leaving) return false
        if (closed || !isShown || !hasWindowFocus() || frame.sheet || width == 0 || height < px(48f)) return false
        val tapped = openedFrom?.takeIf { SystemClock.uptimeMillis() - fieldAt in 0L..1500L }
            ?: webField?.takeIf { frame.web } ?: return false
        openedFrom = null
        val start = RunningSeat.Layout(tapped, frame.bar, 0)
        flight.bind(start, RunningBrowser.Face(RunningBrowser.Status.PAGE, ""), "", false, bounds())
        flight.open(tapped) {
            if (closed || !isShown || !hasWindowFocus() || !action()) flight.cancel()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (flight.busy) return
        val layout = place ?: return
        val state = face ?: return
        if (card.visibility == VISIBLE && state.task) return
        canvas.save()
        canvas.scale(density, density)
        if (held && moving) {
            val ground = frame.bar?.bottom ?: screenHeight - 54f
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = drawing.ink
                style = Paint.Style.STROKE
                strokeWidth = 2f
                pathEffect = DashPathEffect(floatArrayOf(6f, 5f), 0f)
            }
            for (x in listOf(44f, screenWidth - 44f)) canvas.drawCircle(x, ground - 30f, 29f, p)
            if (!state.task) frame.places.getOrNull(3)?.let {
                p.pathEffect = null
                canvas.drawRoundRect(it.x, it.y, it.right, it.bottom, 24f, 24f, p)
            }
        }
        canvas.translate(layout.box.x + travelX, layout.box.y + travelY)
        val name = (RunningBrowser.waiting as? Personal)?.site ?: "Private pages"
        drawing.draw(canvas, layout, state, frame.bubble, name)
        canvas.restore()
    }

    private fun touch(event: MotionEvent): Boolean {
        val layout = place ?: return false
        if (event.actionMasked != MotionEvent.ACTION_DOWN && !open.isPressed) return true
        // Android delivers local coordinates relative to the moving control. Measure throws in workspace space.
        val x = (event.x + open.x) / density
        val y = (event.y + open.y) / density
        fun record() {
            val sample = MotionEvent.obtain(event)
            sample.offsetLocation(x * density - event.x, y * density - event.y)
            tracker?.addMovement(sample)
            sample.recycle()
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val active = RunningBrowser.waiting
                val state = face ?: return false
                if (!flight.outstanding) flight.bind(layout, state, (active as? Personal)?.site ?: "Private pages",
                    frame.bubble, bounds(), RunningHost.picture())
                downX = x
                downY = y
                open.isPressed = true
                if (!layout.row) postDelayed(hold, 380L)
                tracker = VelocityTracker.obtain()
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(x - downX, y - downY) > 10f) moving = true
                if (moving && !layout.row) {
                    removeCallbacks(hold)
                    dismissCard()
                    if (held) {
                        flight.cancel()
                        travelX = x - downX
                        travelY = y - downY
                        key.translationX = travelX * density
                        key.translationY = travelY * density
                        invalidate()
                    } else if (dragUp || downY > y && downY - y > kotlin.math.abs(x - downX)) {
                        dragUp = true
                        flight.follow((downY - y) / (screenHeight * .55f))
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                record()
                tracker?.computeCurrentVelocity(1000)
                val speed = -(tracker?.yVelocity ?: 0f) / density / 1000
                when {
                    moving && held && !layout.row -> drop(x, y)
                    moving && dragUp && !layout.row -> {
                        val commit = RunningSeat.restore(downY - y, speed, screenHeight)
                        flight.release(speed, commit) { openNow() }
                    }
                    !moving && !held -> open.performClick()
                }
                resetFinger()
                return true
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                if (dragUp || held) flight.cancel()
                resetFinger()
                return true
            }
        }
        record()
        return true
    }

    private fun resetFinger() {
        open.isPressed = false
        tracker?.recycle()
        tracker = null
        if (held && moving) positionFrame(null)
        held = false
        dragUp = false
        moving = false
        removeCallbacks(hold)
        travelX = 0f
        travelY = 0f
        invalidate()
    }

    private fun drop(x: Float, y: Float) {
        if (frame.places.getOrNull(3)?.contains(x, y) == true) {
            putAway()
            return
        }
        val side = if (x < screenWidth / 2f) Side.LEFT else Side.RIGHT
        val baseline = frame.bar?.bottom ?: screenHeight - 54f
        val edge = if (y in baseline - 82f..baseline + 14f || face?.key != null) null else y - 30f
        move(side, edge?.coerceAtLeast(30f))
    }

    private fun move(side: Side, edge: Float?) {
        position = RunningSeat.Position(side, edge)
        prefs.edit().putBoolean("left", side == Side.LEFT).putFloat("edge", edge ?: -1f).apply()
        dismissCard()
        redraw()
    }

    private fun restore(id: String? = null) {
        dismissCard()
        if (flight.leaving) return
        if (flight.outstanding) {
            flight.reverse()
            return
        }
        val state = face ?: return
        val layout = place ?: return
        val active = RunningBrowser.waiting
        flight.bind(layout, state, (active as? Personal)?.site ?: "Private pages",
            frame.bubble, bounds(), if (id == null) RunningHost.picture() else null)
        if (layout.row) activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(windowToken, 0)
        if (state.isPrivate) flight.privateChange(true) { openNow() }
        else flight.restore { openNow(id) }
    }

    private fun openNow(id: String? = null) {
        if (closed || !hasWindowFocus() || !isShown || !RunningHost.open(activity, id)) flight.cancel()
    }

    private fun pressKey() {
        val page = RunningBrowser.waiting as? Personal ?: return
        when (face?.key) {
            Key.STOP -> {
                RunningHost.stop(page)
                dismissCard()
                notice("Claude is out. ${page.taskName} is still open.", "Look") { restore() }
            }
            Key.PLAY -> RunningHost.sound(page.id, true)
            Key.PAUSE -> RunningHost.sound(page.id, false)
            null -> Unit
        }
    }

    private fun putAway() {
        val page = RunningBrowser.waiting
        val putAway = RunningBrowser.putAway { if (page is Personal) RunningHost.sound(page.id, false) }
        if (!putAway) return
        dismissCard()
        RunningHost.discardPicture()
        if (page is Personal && page.playing) {
            notice("The sound is paused.", "Play on") { RunningHost.sound(page.id, true) }
        }
    }

    private fun label(words: String, size: Float, color: Int, click: (() -> Unit)? = null): TextView =
        TextView(activity).apply {
            text = words
            setTextColor(color)
            textSize = size
            typeface = drawing.body
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(px(8f), px(4f), px(8f), px(4f))
            if (click != null) {
                isFocusable = true
                minimumHeight = px(48f)
                minimumWidth = px(48f)
                filterTouchesWhenObscured = true
                setOnClickListener { click() }
            }
        }

    private fun notice(words: String, action: String? = null, run: (() -> Unit)? = null) {
        pending = Notice(words, SystemClock.uptimeMillis(), action, run)
        showNotice()
    }

    private fun showNotice() {
        if (frame.open || frame.sheet || !frame.hasBar || height == 0) return
        val notice = pending ?: return
        pending = null
        if (SystemClock.uptimeMillis() - notice.at > 10_000L) return
        line.removeAllViews()
        line.background = GradientDrawable().apply { setColor(drawing.tint); cornerRadius = px(20f).toFloat() }
        line.addView(label(notice.text, 15f, drawing.ink), LinearLayout.LayoutParams(0, -1, 1f))
        if (notice.action != null) line.addView(label(notice.action, 16f, drawing.ink) {
            line.visibility = GONE
            notice.run?.invoke()
        })
        val top = frame.bar?.y ?: screenHeight - 114f
        position(line, 14f, top - 64f, screenWidth - 28f, 56f)
        removeCallbacks(hideLine)
        postDelayed(hideLine, if (notice.action == null) 4200L else 6000L)
    }

    private fun showCard() {
        val page = RunningBrowser.waiting ?: return
        val state = face ?: return
        if (state.task) flight.cancel()
        val right = position.side == Side.RIGHT
        val color = drawing.contrast(state)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12f), px(14f), px(12f), px(12f))
        }
        fun row(words: String, action: () -> Unit) { content.addView(label(words, 17f, color, action)) }
        fun heading(name: String, detail: String) {
            content.addView(label(name, 23f, color).apply { typeface = drawing.display })
            content.addView(label(detail, 15f, color))
        }
        when (page) {
            is Private -> {
                heading("Private pages", if (page.locked) "Locked" else "Open")
                row(if (page.locked) "Unlock" else "Open") { restore() }
                row("Close all") { RunningHost.closePrivate(activity) }
            }
            is Personal -> if (page.taskName != null) {
                heading(page.taskName, if (page.needsOwner) "Claude waits for you on the page."
                    else "Claude is paused while you are in Lemma")
                row("Open the page") { restore() }
                row("Stop") { pressKey() }
            } else {
                heading(page.title, page.site)
                for (previous in page.recent) row(previous.name) { restore(previous.id) }
                row("Small window") { if (RunningHost.small(page.id)) dismissCard() }
                row("Put away") { putAway() }
            }
        }
        val corner = px(28f).toFloat()
        val tip = px(6f).toFloat()
        card.background = GradientDrawable().apply {
            setColor(drawing.ring(state))
            cornerRadii = floatArrayOf(corner, corner, corner, corner, if (right) tip else corner,
                if (right) tip else corner, if (right) corner else tip, if (right) corner else tip)
        }
        card.removeAllViews()
        card.addView(content)
        val w = (screenWidth - 24f).coerceAtMost(296f)
        val bottom = (screenHeight - 124f).coerceAtLeast(60f)
        content.measure(MeasureSpec.makeMeasureSpec(px(w), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(px(bottom - 12f), MeasureSpec.AT_MOST))
        val h = content.measuredHeight / density
        position(shade, 0f, 0f, screenWidth, screenHeight)
        position(card, if (right) screenWidth - 14f - w else 14f, bottom - h, w, h)
        key.visibility = GONE
        invalidate()
        open.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        card.scrollTo(0, 0)
    }

    private fun dismissCard() {
        if (card.visibility != VISIBLE) return
        if (!flight.outstanding) flight.cancel()
        card.visibility = GONE
        invalidate()
        shade.visibility = GONE
        card.removeAllViews()
        open.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        if (face?.key != null && place != null) key.visibility = VISIBLE
    }

    override fun back(): Boolean {
        if (flight.outstanding) {
            flight.reverse()
            return true
        }
        if (card.visibility != VISIBLE) return false
        dismissCard()
        return true
    }

    private inner class PageActions : AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            fun action(id: Int, title: String) = info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, title))
            action(AccessibilityNodeInfo.ACTION_CLICK, "Open")
            if (place?.row != true) {
                action(MOVE, "Move to the other side")
                if (face?.task == false) action(AWAY, "Put away")
                action(CARD, "Show details")
            }
            if (face?.task == true) action(STOP, "Stop")
        }
        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            when (action) {
                MOVE -> move(if (position.side == Side.RIGHT) Side.LEFT else Side.RIGHT, null)
                AWAY -> putAway()
                CARD -> showCard()
                STOP -> if (face?.task == true) pressKey() else return false
                else -> return super.performAccessibilityAction(host, action, args)
            }
            return true
        }
    }

    override fun close() {
        closed = true
        flight.cancel()
        resetFinger()
        dismissCard()
        removeCallbacks(hideLine)
        removeCallbacks(poll)
        playback?.close()
        subscription.close()
    }

    private companion object {
        var lockHint = false
        const val MOVE = 0x010a0061
        const val AWAY = 0x010a0062
        const val CARD = 0x010a0063
        const val STOP = 0x010a0064
    }
}
