package org.lemma.browser.shell.mini

import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.View
import android.view.ViewGroup

/** Stands in for GeckoView's listener: like Gecko, it may draw one more frame for each changed surface. */
private class Gecko : TextureView.SurfaceTextureListener {
    val reports = mutableListOf<String>()
    var framesDue = 0
    private fun changed(what: String) { reports += what; framesDue++ }
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) =
        changed("available ${width}x$height")
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) =
        changed("size ${width}x$height")
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { reports += "destroyed"; return true }
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = changed("frame")
}

/** The page is at rest: the only frames are the ones drawn for a report. */
private fun rest(view: TextureView, gecko: Gecko, texture: SurfaceTexture): Int {
    var frames = 0
    while (gecko.framesDue > 0 && frames < 100) {
        gecko.framesDue--
        frames++
        checkNotNull(view.surfaceTextureListener).onSurfaceTextureUpdated(texture)
    }
    return frames
}

fun main() {
    val page = ViewGroup()
    MiniSurfaceReports.install(page)
    page.addView(View())
    // GeckoView sets its listener, then adds the view. A second backend change makes another TextureView.
    repeat(2) {
        val gecko = Gecko()
        val view = TextureView().apply { surfaceTextureListener = gecko }
        page.addView(view)
        val wrapper = checkNotNull(view.surfaceTextureListener as? MiniSurfaceReports) { "The listener is not wrapped" }
        page.addView(view)
        check(view.surfaceTextureListener === wrapper) { "The listener was wrapped twice" }

        val first = SurfaceTexture()
        wrapper.onSurfaceTextureAvailable(first, 300, 400)
        val frames = rest(view, gecko, first)
        check(frames == 1) { "A page at rest was drawn $frames times" }
        repeat(20) { wrapper.onSurfaceTextureUpdated(first) }
        check(gecko.reports == listOf("available 300x400")) { gecko.reports.toString() }

        wrapper.onSurfaceTextureSizeChanged(first, 320, 400)
        rest(view, gecko, first)
        check(gecko.reports == listOf("available 300x400", "size 320x400")) { gecko.reports.toString() }

        val second = SurfaceTexture()
        repeat(5) { wrapper.onSurfaceTextureUpdated(second) }
        check(gecko.reports.drop(2) == listOf("frame")) { "Another texture must be reported once: ${gecko.reports}" }

        check(wrapper.onSurfaceTextureDestroyed(second)) { "The answer about the removed surface was lost" }
        wrapper.onSurfaceTextureAvailable(second, 320, 400)
        repeat(5) { wrapper.onSurfaceTextureUpdated(second) }
        check(gecko.reports.drop(3) == listOf("destroyed", "available 320x400")) { gecko.reports.toString() }
        check(wrapper.passed == 4) { "Reports counted: ${wrapper.passed}" }
    }
    println("A58_MINI_SURFACE_PASS")
}
