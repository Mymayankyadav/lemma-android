package io.github.mymayankyadav.lemma.browser.local

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Button
import android.widget.FrameLayout
import io.github.mymayankyadav.lemma.browser.local.resource.*
import java.util.concurrent.Executors

/** One authenticated tab host. Picker results belong to this host only and never enter web navigation.
 * Owner and feature predicates are current snapshots safe to read from the decoder worker. */
internal class AndroidLocalFiles(
    private val context: Context,
    private val tabs: LocalTabPort,
    private val admission: PickerAdmission,
    private val expiresAt: Long,
    private val pick: ((Uri?, Int) -> Unit) -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lemma-local-media") }
    private val grants = mutableMapOf<MediaHandle, AndroidDocumentGrant>()
    private val panel = LocalMediaPanel(::show, ::follow) { source, millis ->
        grants[source]?.let { LocalPlayback(context, it, source, millis, worker) }
    }
    private var pending: (() -> Unit)? = null
    private var picking = false
    @Volatile private var closed = false
    @Volatile private var visible = false

    private fun active() = !closed && SystemClock.elapsedRealtime() < expiresAt && admission.enabled()
    private val expiry = object : Runnable {
        override fun run() {
            if (!active()) { close(); return }
            for ((handle, grant) in grants.toMap()) {
                if (!runCatching { grant.valid() }.getOrDefault(false)) revoke(handle)
            }
            if (panel.source?.let { !tabs.selected(it) } == true) panel.clear()
            main.postDelayed(this, minOf(500L, (expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(1)))
        }
    }

    init { main.post(expiry) }

    fun foreground(value: Boolean) {
        if (closed) return
        visible = value
        tabs.foreground(value)
        if (!value) {
            panel.clear()
            grants.keys.forEach(MediaHandle::cancel)
        } else {
            val next = pending
            pending = null
            next?.invoke()
        }
    }

    /** Mount this action in the installed resource switcher. The picker cannot force a workflow grant. */
    fun chooseButton(container: FrameLayout, done: (MediaHandle?, MediaFailure?) -> Unit): Button =
        Button(context).apply {
            text = "Choose a local file"
            setOnClickListener {
                choose { handle, failure ->
                    if (handle != null) show(handle, handle.info.first(), container)
                    done(handle, failure)
                }
            }
        }

    fun choose(done: (MediaHandle?, MediaFailure?) -> Unit) {
        if (picking || !active() || !visible || !tabs.available()) return done(null, MediaFailure.UNAVAILABLE)
        picking = true
        pick { uri, flags ->
            if (closed) return@pick
            val read = flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0
            if (uri == null || !admission.accepts(uri.scheme == "content", read, true, false)) {
                picking = false
                done(null, if (uri == null) MediaFailure.CANCELLED else MediaFailure.REVOKED)
            } else {
                // Android may deliver the result before onResume or before focus returns.
                val open = { admit(uri, done) }
                if (visible) open() else pending = open
            }
        }
    }

    private fun admit(uri: Uri, done: (MediaHandle?, MediaFailure?) -> Unit) {
        if (!active() || !visible || !tabs.available()) {
            picking = false
            return done(null, MediaFailure.UNAVAILABLE)
        }
        val grant = AndroidDocumentGrant(context, uri, expiresAt, ::active)
        worker.execute {
            val result = runCatching { AndroidLocalReader.open(grant) }
            main.post {
                picking = false
                val reader = result.getOrNull()
                if (reader == null || !active() || !visible || !runCatching { grant.valid() }.getOrDefault(false)) {
                    reader?.close()
                    grant.close()
                    if (!closed) done(null, result.exceptionOrNull()?.reason() ?: MediaFailure.REVOKED)
                    return@post
                }
                lateinit var handle: MediaHandle
                handle = MediaHandle(grant, reader, { visible && !closed && tabs.selected(handle) })
                if (!runCatching { tabs.open(handle) }.getOrDefault(false)) {
                    handle.close()
                    done(null, MediaFailure.UNAVAILABLE)
                } else {
                    panel.clear()
                    grants[handle] = grant
                    done(handle, null)
                }
            }
        }
    }

    fun show(source: MediaHandle, target: MediaTarget, container: FrameLayout) {
        render(source, container) { source.show(target) }
    }

    fun follow(original: Original, container: FrameLayout) {
        render(original.owner, container) { original.owner.follow(original) }
    }

    fun capture(
        source: MediaHandle, targets: List<MediaTarget>, contactSheet: Boolean,
        container: FrameLayout, result: (MediaBatch?, MediaFailure?) -> Unit,
    ) {
        if (targets.size !in 1..MAX_BATCH) return result(null, MediaFailure.OUT_OF_RANGE)
        val ordered = targets.toList()
        render(source, container, result) { source.capture(ordered, contactSheet) }
    }

    private fun render(
        source: MediaHandle, container: FrameLayout, done: (MediaBatch?, MediaFailure?) -> Unit = { _, _ -> },
        read: () -> MediaBatch,
    ) {
        if (source !in grants || !visible || !active() || !tabs.selected(source))
            return done(null, MediaFailure.UNAVAILABLE)
        val token = panel.loading(source, container)
        worker.execute {
            val result = runCatching { read() }
            main.post {
                val batch = result.getOrNull()
                if (!panel.current(token) || !visible || !source.available() || source !in grants) {
                    batch?.close()
                    if (panel.current(token)) panel.clear()
                    if (!closed) done(null, result.exceptionOrNull()?.reason() ?: MediaFailure.CANCELLED)
                    return@post
                }
                if (batch == null) {
                    val reason = checkNotNull(result.exceptionOrNull()).reason()
                    panel.error(reason)
                    done(null, reason)
                } else {
                    panel.display(source, batch, container)
                    done(batch, null)
                }
            }
        }
    }

    fun back(): Boolean {
        if (closed) return false
        val current = grants.keys.singleOrNull { tabs.selected(it) }
        val handled = tabs.back()
        if (handled && current != null && !tabs.selected(current)) {
            panel.clear()
            grants.remove(current)
            current.close()
        }
        return handled
    }

    fun releasePreviews() {
        panel.clear()
        grants.keys.forEach(MediaHandle::cancel)
    }

    fun cancel(handle: MediaHandle) {
        if (panel.source === handle) panel.clear()
        handle.cancel()
    }

    fun revoke(handle: MediaHandle) {
        if (grants.remove(handle) == null) return
        if (panel.source === handle) panel.clear()
        handle.revoke()
        tabs.revoke(handle)
    }

    fun close(handle: MediaHandle) {
        grants.remove(handle)
        if (panel.source === handle) panel.clear()
        handle.close()
        tabs.close(handle)
    }

    override fun close() {
        if (closed) return
        closed = true
        pending = null
        main.removeCallbacks(expiry)
        panel.clear()
        grants.keys.toList().forEach(MediaHandle::close)
        grants.clear()
        tabs.close()
        // Already queued work observes closed and disposes any late material.
        worker.shutdown()
    }

    private fun Throwable.reason() = when (this) {
        is MediaProblem -> reason
        is SecurityException -> MediaFailure.REVOKED
        is OutOfMemoryError -> MediaFailure.MEMORY
        else -> MediaFailure.CORRUPT
    }
}
