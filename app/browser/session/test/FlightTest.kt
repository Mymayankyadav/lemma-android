package io.github.mymayankyadav.lemma.browser

import io.github.mymayankyadav.lemma.browser.FlightTiming.Curve
import io.github.mymayankyadav.lemma.browser.RunningSeat.Box
import java.io.File
import kotlin.math.abs

/** Deterministic host clock. Read the actual paths shipped to Android. */
fun main(args: Array<String>) {
    val curves = Curve.entries.associateWith { curve ->
        val path = File(args.single(), "line_${curve.name.lowercase()}.xml").readText()
        Regex("""control[XY][12]="([.0-9]+)"""").findAll(path).map { it.groupValues[1].toFloat() }.toList().also {
            check(it.size == 4 && it.all { v -> v in 0f..1f })
        }
    }
    fun at(curve: Curve, progress: Float): Float {
        val points = curves.getValue(curve)
        fun cubic(t: Float, a: Float, b: Float): Float {
            val u = 1f - t
            return 3f * u * u * t * a + 3f * u * t * t * b + t * t * t
        }
        var low = 0f
        var high = 1f
        repeat(20) {
            val mid = (low + high) / 2f
            if (cubic(mid, points[0], points[2]) < progress) low = mid else high = mid
        }
        return cubic((low + high) / 2f, points[1], points[3])
    }

    val timings = with(FlightTiming) { listOf(PAGE_MINIMISE, PAGE_RETURN, PAGE_OPEN, PAGE_HOME, BUTTON_PUT,
        BUTTON_BACK, BUTTON_MOVE, BUTTON_LIFT, BUTTON_KEY, PRIVATE_IN, PRIVATE_OUT, NET_CLOSES, NET_GONE, PLACE_WEB) }
    check(timings.map { it.name }.toSet().size == 14)
    val start = FlightFrame.page(Box(0f, 0f, 390f, 704f))
    val button = FlightFrame(Box(266f, 706f, 110f, 60f), 30f, violet = 1f, net = 0f, progress = 1f)
    var samples = 0
    for (motion in timings) {
        check(motion.clockMs(0f, false) == 0L)
        check(motion.clockMs(.4f, false) == 0L)
        check(motion.clockMs(1f, true) == 0L)
        check(motion.clockMs(0f, true) == motion.handoffMs.toLong())
        check(motion.parts.all { it.start >= 0 && it.ms >= 0 && it.start + it.ms <= motion.ms })
        for ((a, b) in listOf(start to button, button to start)) {
            check(a.towards(b, motion, 0f, ::at) == a)
            check(a.towards(b, motion, motion.ms.toFloat(), ::at) == b)
            check(a.towards(b, motion, motion.ms + 100f, ::at) == b)
            for (share in listOf(.25f, .5f, .75f)) {
                val frame = a.towards(b, motion, share * motion.ms, ::at)
                val box = frame.box
                check(box.w > 0f && box.h > 0f && box.x >= 0f && box.y >= 0f)
                check(box.right <= 390.01f && box.bottom <= 820.01f)
                check(frame.radius >= 0 && frame.radius <= minOf(box.w, box.h) / 2)
                check(frame.cover in 0f..1f && frame.violet in 0f..1f && frame.net in 0f..1f)
                check(frame.stopX in 24f..366f && frame.stopY in 24f..796f)
                samples++
            }
            val interrupted = a.towards(b, motion, .4f * motion.ms, ::at)
            check(interrupted.towards(a, motion, 0f, ::at) == interrupted)
            val second = interrupted.towards(a, motion, 48f, ::at)
            val third = second.towards(b, motion, 48f, ::at)
            check(third.towards(a, motion, motion.ms.toFloat(), ::at) == a)
        }
    }
    check(FlightTiming.PAGE_OPEN.handoffMs == 300)
    check(FlightTiming.PRIVATE_IN.handoffMs == 340)
    check(FlightTiming.PRIVATE_IN.parts.single { it.name == "pv.o" }.ms == 150)
    val task = RunningBrowser.Personal("local", "example.test", "A page", 1, taskName = "Read timetable")
    val state = RunningBrowser.face(task, 0L)
    check(state.key == RunningBrowser.Key.STOP)
    val place = checkNotNull(RunningSeat.place(390f, 820f, RunningSeat.Frame(),
        RunningSeat.Position(RunningSeat.Side.RIGHT), state))
    val small = FlightFrame.button(place, state)
    var current = start
    repeat(10) { n ->
        val timing = if (n % 2 == 0) FlightTiming.PAGE_MINIMISE else FlightTiming.PAGE_RETURN
        val end = if (n % 2 == 0) small else start
        check(current.towards(end, timing, 0f, ::at) == current)
        current = current.towards(end, timing, 55f, ::at)
        check(current.stopX in 24f..366f && current.stopY in 24f..796f)
        if (n == 9) {
            current = current.towards(end, timing, timing.ms.toFloat(), ::at)
            check(current == start)
        }
    }
    // For every displayed step of the outward and return paths, the entire Stop target fits.
    for ((a, b, step) in listOf(Triple(start, small, FlightTiming.PAGE_MINIMISE),
        Triple(small, start, FlightTiming.PAGE_RETURN))) {
        for (ms in 0..step.ms) {
            val shown = a.towards(b, step, ms.toFloat(), ::at)
            check(shown.stopX in 24f..366f && shown.stopY in 24f..796f)
        }
    }
    check(!FlightFrame.minimise(55.9f, .49f))
    check(FlightFrame.minimise(56f, 0f) && FlightFrame.minimise(1f, .5f))
    check(FlightFrame.spring(0f, .8f, 170f) == 0f)
    check(abs(FlightFrame.spring(600f, .8f, 170f) - 1f) < .002f)
    println("A61_FLIGHT_PASS ${timings.size} motions $samples sampled frames")
}
