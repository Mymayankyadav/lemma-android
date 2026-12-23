package io.github.mymayankyadav.lemma.browser

import io.github.mymayankyadav.lemma.browser.RunningBrowser.Key
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Personal
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Private
import io.github.mymayankyadav.lemma.browser.RunningBrowser.Status
import io.github.mymayankyadav.lemma.browser.RunningSeat.Box
import io.github.mymayankyadav.lemma.browser.RunningSeat.Frame
import io.github.mymayankyadav.lemma.browser.RunningSeat.Position
import io.github.mymayankyadav.lemma.browser.RunningSeat.Side

/** Run from the host without a window, engine or network. */
fun main() {
    val personal = Personal("1", "example.test", "A page", 7)
    val at = 90_000L
    val paused = personal.copy(taskName = "Find a page", playing = true, loading = true)
    val cases = listOf(
        paused.copy(needsOwner = true) to Status.NEEDS_YOU, paused.copy(connected = false) to Status.PAUSED,
        Private(true) to Status.PRIVATE_LOCKED, Private(false) to Status.PRIVATE,
        personal.copy(connected = false, playing = true) to Status.OFFLINE,
        personal.copy(playing = true, loading = true) to Status.PLAYING,
        personal.copy(pausedAt = at - 59_999, loading = true) to Status.SILENT,
        personal.copy(loading = true) to Status.LOADING, personal.copy(pausedAt = at - 60_000) to Status.PAGE,
    )
    check(cases.map { it.second }.toSet() == Status.entries.toSet())
    for ((page, status) in cases) {
        val face = RunningBrowser.face(page, at)
        check(face.status == status)
        check((face.key == Key.STOP) == (status in setOf(Status.NEEDS_YOU, Status.PAUSED)))
        if (page is Private) {
            check(face.letter.isEmpty() && face.count == 0 && face.key == null)
            check(Private::class.java.declaredFields.none { it.type == String::class.java })
        }
        // Changing windows cannot leave a prior page's identity in a Private face, including its spoken words.
        RunningBrowser.aside(personal.copy(site = "secret.example", title = "Hidden heading"))
        RunningBrowser.aside(Private(true))
        if (page is Personal) RunningBrowser.update(page)
        val hidden = RunningBrowser.face(checkNotNull(RunningBrowser.waiting), at)
        check(hidden.words == "Private pages, locked" && hidden.letter.isEmpty() && hidden.count == 0)
        check(listOf("secret", "Hidden heading").none { it in hidden.toString() })
    }
    check(RunningBrowser.face(personal.copy(count = 123), at).count == 99)
    check(RunningBrowser.face(personal.copy(count = 1), at).size == "disc")
    RunningBrowser.aside(paused)
    check(!RunningBrowser.putAway { error("Stop must stay reachable") })
    RunningBrowser.aside(personal.copy(playing = true))
    var called = false
    check(RunningBrowser.putAway { called = true } && called)
    RunningBrowser.clear()
    check(RunningBrowser.waiting == null && !RunningBrowser.putAway)
    var checks = 0
    for (width in listOf(320, 360, 390, 393, 412, 600, 1180)) for (scale in listOf(1, 2))
        for (side in Side.entries) for (live in listOf(true, false)) for ((page, _) in cases) {
            val w = width.toFloat()
            val h = 820f
            val face = RunningBrowser.face(page, at)
            val wide = width >= 900
            val placeWidth = if (wide) 72f else (w - 28f) / 4
            val places = (0..3).map { i -> Box(w - 14 - (4 - i) * placeWidth, if (wide) 706f else 770f, placeWidth, 48f) }
            val bar = if (wide) Box(14f, 704f, 580f, 60f) else Box(14f, h - 114f, w - 28f, 60f)
            val frame = Frame(bar = bar, tablet = wide, places = places)
            val pos = Position(side)
            val regular = checkNotNull(RunningSeat.place(w, h, frame, pos, face))
            check(regular.space == if (wide) 0 else if (face.key != null) 118 else 68)
            check(regular.box.h >= 48 && regular.box.w >= 48 && !regular.box.overlaps(checkNotNull(regular.bar)))
            check(places.none(regular.box::overlaps))
            check(regular.bar.w >= if (live) 48 + 40 * scale else 48)
            check((RunningSeat.place(w, h, frame.copy(web = true), pos, face) != null) == face.task)
            check(RunningSeat.place(w, h, frame.copy(sheet = true), pos, face) == null)
            val tucked = checkNotNull(RunningSeat.place(w, h, frame, pos.copy(edge = 1f), face))
            check(tucked.edge == (!wide && face.key == null))
            if (tucked.edge) check(tucked.space == 0 && tucked.box.y == 30f)
            for (bubble in listOf(false, true)) for (typed in listOf(false, true)) {
                val x = if (bubble) 76f else 74f
                val size = if (face.key == null) 75f else if (width == 320 && typed) 48f else 91f
                val row = checkNotNull(RunningSeat.place(w, h, frame.copy(open = true, bubble = bubble,
                    slot = Box(x, 500f, size, 48f)), pos, face))
                check(row.row && row.space == 0 && row.box.h == 48f && row.box.x == x && row.box.y == 500f)
                check(row.keyOnly == (face.key != null && typed && width == 320))
                check(row.box.w >= 48 && row.box.right + 6 + 48 <= w - 14)
                checks++
            }
        }
    val task = RunningBrowser.face(paused, at)
    val answer = Frame(hasBar = false, answer = Box(14f, 430f, 340f, 48f), keyboard = 300f)
    check(RunningSeat.place(390f, 840f, answer, Position(), task)?.box?.bottom == 420f)
    check(RunningSeat.place(390f, 840f, answer, Position(), RunningBrowser.face(personal, at)) == null)
    check(!RunningSeat.restore(90f, .49f, 800f) && RunningSeat.restore(96f, .01f, 800f))
    check(RunningSeat.restore(1f, .5f, 800f))
    println("A61_RUNNING_PASS $checks layouts")
}
