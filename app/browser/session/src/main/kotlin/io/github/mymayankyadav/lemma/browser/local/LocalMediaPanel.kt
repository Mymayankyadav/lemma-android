package io.github.mymayankyadav.lemma.browser.local

import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.local.resource.*
import kotlin.math.roundToLong

/** Native content only. The parent owns the tab and switcher chrome. */
internal class LocalMediaPanel(
    private val show: (MediaHandle, MediaTarget, FrameLayout) -> Unit,
    private val follow: (Original, FrameLayout) -> Unit,
    private val player: (MediaHandle, Long) -> LocalPlayback?,
) {
    private var surface: ScrollView? = null
    private var playback: LocalPlayback? = null
    private var body: LinearLayout? = null
    private var currentToken: Any? = null
    var source: MediaHandle? = null
        private set

    fun loading(handle: MediaHandle, container: FrameLayout): Any {
        clear()
        source = handle
        val content = LinearLayout(container.context).apply { orientation = LinearLayout.VERTICAL }
        val page = ScrollView(container.context).apply {
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            addView(content)
        }
        surface = page
        body = content
        container.addView(page)
        content.addView(TextView(content.context).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            text = "Decoding local media…"
        })
        return Any().also { currentToken = it }
    }

    fun current(token: Any) = token === currentToken

    fun clear() {
        playback?.close()
        playback = null
        currentToken = null
        source = null
        body?.removeAllViews()
        body = null
        surface?.let { (it.parent as? FrameLayout)?.removeView(it) }
        surface = null
    }

    fun error(reason: MediaFailure) {
        val parent = body ?: return
        parent.removeAllViews()
        parent.addView(TextView(parent.context).apply {
            text = when (reason) {
                MediaFailure.REVOKED -> "Access ended. Choose the file again."
                MediaFailure.PROTECTED -> "Protected media is unavailable."
                MediaFailure.MEMORY -> "Not enough memory. Try fewer samples."
                else -> "This local file is unavailable."
            }
        })
    }

    fun display(handle: MediaHandle, result: MediaBatch, container: FrameLayout) {
        val parent = body ?: return
        val context = parent.context
        parent.removeAllViews()
        fun label(value: String) = parent.addView(TextView(context).apply {
            text = value
            isSaveEnabled = false
            setPadding(12, 12, 12, 12)
        })
        fun button(value: String, action: () -> Unit) = parent.addView(Button(context).apply {
            text = value
            setOnClickListener { action() }
        })
        fun pixels(title: String, image: NativePixels) {
            val view = object : View(context) {
                override fun onDraw(canvas: Canvas) {
                    if (width > 0 && height > 0) image.draw(canvas, Rect(0, 0, width, height))
                }
            }.apply {
                contentDescription = title
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            }
            val height = ((if (result.samples.size == 1) 320 else 192) * context.resources.displayMetrics.density).toInt()
            parent.addView(view, LinearLayout.LayoutParams(-1, height))
        }
        if (result.partial) label("Partial result · " + result.samples.count { it.failure != null } + " missing")
        if (result.sheetFailure != null) label("Contact sheet unavailable")
        (result.contactSheet() as? NativePixels)?.let { pixels("Contact sheet in requested order", it) }
        for (sample in result.samples) {
            label(sample.label())
            when (val preview = result.preview(sample.ordinal)) {
                is NativeText -> label(preview.value.orEmpty())
                is NativePixels -> pixels(sample.label(), preview)
                else -> continue
            }
            if (result.samples.size > 1) sample.original?.let { link ->
                button("Open original · " + sample.label()) { follow(link, container) }
            }
        }
        if (result.samples.size != 1) return
        when (val target = result.samples.single().requested) {
            is MediaTarget.Page -> {
                val pages = checkNotNull(handle.info.pages)
                label("Page ${target.index + 1} of $pages")
                if (target.index > 0) button("Previous page") { show(handle, MediaTarget.Page(target.index - 1), container) }
                if (target.index + 1 < pages) button("Next page") { show(handle, MediaTarget.Page(target.index + 1), container) }
            }
            is MediaTarget.Time -> {
                if (!result.partial) {
                    playback = player(handle, target.millis)
                    playback?.let { parent.addView(it) }
                }
                val last = checkNotNull(handle.info.durationMs) - 1
                parent.addView(SeekBar(context).apply {
                    max = 1000
                    progress = if (last > 0) (target.millis * 1000.0 / last).toInt() else 0
                    contentDescription = "Preview video position"
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onStartTrackingTouch(bar: SeekBar) = Unit
                        override fun onStopTrackingTouch(bar: SeekBar) {
                            show(handle, MediaTarget.Time((last * (bar.progress / 1000.0)).roundToLong()), container)
                        }
                        override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = Unit
                    })
                })
            }
            MediaTarget.Still -> Unit
        }
    }
}
