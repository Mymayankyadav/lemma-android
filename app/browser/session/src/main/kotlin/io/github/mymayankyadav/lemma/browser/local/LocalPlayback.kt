package io.github.mymayankyadav.lemma.browser.local

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.LinearLayout
import io.github.mymayankyadav.lemma.browser.local.resource.MediaHandle
import java.util.concurrent.Executor

/** Explicit local playback receives only a checked descriptor. Sampling uses the independent codec reader. */
internal class LocalPlayback(
    context: Context,
    private val grant: AndroidDocumentGrant,
    private val source: MediaHandle,
    private val atMillis: Long,
    private val worker: Executor,
) : LinearLayout(context), AutoCloseable, SurfaceHolder.Callback {
    private val main = Handler(Looper.getMainLooper())
    private val video = SurfaceView(context).apply {
        contentDescription = "Local video"
        setSecure(true)
    }
    private val control = Button(context)
    private var player: MediaPlayer? = null
    private var ticket: Any? = null
    private var closed = false

    init {
        orientation = VERTICAL
        video.holder.addCallback(this)
        addView(video, LayoutParams(-1, (220 * resources.displayMetrics.density).toInt()))
        control.text = "Play from this position"
        control.setOnClickListener {
            if (closed || !source.available()) { close(); return@setOnClickListener }
            if (ticket != null) {
                release()
                control.text = "Play from this position"
            } else prepare()
        }
        addView(control)
    }

    private fun prepare() {
        if (!video.holder.surface.isValid) return
        val id = Any()
        ticket = id
        control.text = "Stop playback"
        worker.execute {
            val descriptor = runCatching { grant.descriptor() }.getOrNull()
            main.post {
                if (descriptor == null) { unavailable(id); return@post }
                descriptor.use {
                    if (ticket !== id || !source.available() || !video.holder.surface.isValid) {
                        unavailable(id)
                        return@post
                    }
                    try {
                        val media = MediaPlayer()
                        player = media
                        media.setDisplay(video.holder)
                        media.setDataSource(it.fileDescriptor)
                        media.setOnErrorListener { _, _, _ -> unavailable(id); true }
                        media.setOnCompletionListener {
                            if (ticket === id) { release(); control.text = "Play again" }
                        }
                        media.setOnPreparedListener {
                            if (ticket !== id || !source.available()) { unavailable(id); return@setOnPreparedListener }
                            runCatching {
                                if (atMillis > 0) media.seekTo(atMillis, MediaPlayer.SEEK_CLOSEST)
                                else media.start()
                            }.onFailure { unavailable(id) }
                        }
                        media.setOnSeekCompleteListener {
                            if (ticket === id && source.available()) runCatching { media.start() }.onFailure { unavailable(id) }
                            else unavailable(id)
                        }
                        media.prepareAsync()
                    } catch (_: Exception) { unavailable(id) }
                }
            }
        }
    }

    private fun unavailable(id: Any) {
        if (id !== ticket) return
        release()
        control.text = "Playback unavailable"
    }

    private fun release() {
        ticket = null
        player?.release()
        player = null
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        release()
        control.text = "Play from this position"
    }

    override fun close() {
        closed = true
        video.holder.removeCallback(this)
        release()
    }
}
