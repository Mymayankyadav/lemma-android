package io.github.mymayankyadav.lemma.browser.local.resource

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Linked originals are local capabilities. No URI, stream or transferable path leaves the reader. */
internal class Original internal constructor(
    internal val owner: MediaHandle, internal val generation: Long, val target: MediaTarget,
)

internal data class Sample(
    val ordinal: Int, val requested: MediaTarget, val decodedMillis: Long? = null,
    val original: Original? = null, val failure: MediaFailure? = null,
) {
    fun label(): String = when (requested) {
        MediaTarget.Still -> "Image"
        is MediaTarget.Page -> "Page " + (requested.index.toLong() + 1)
        is MediaTarget.Time -> requested.millis.toString() + " → " + (decodedMillis ?: "—") + " ms"
    } + if (failure == null) "" else " · Missing"
}

internal class MediaBatch internal constructor(
    val samples: List<Sample>, val revision: Long, val sheetFailure: MediaFailure?,
    private val images: Material, private val available: () -> Boolean,
) : AutoCloseable {
    val partial get() = sheetFailure != null || samples.any { it.failure != null }
    fun preview(index: Int): MediaPreview? = if (available()) images.get(index) else null
    fun contactSheet(): MediaPreview? = preview(-1)
    override fun close() = images.close()
}

/** Own every allocated native preview immediately. Cancellation can happen on another thread. */
internal class Material(private val maxBytes: Long) : AutoCloseable {
    private val images = mutableMapOf<Int, MediaPreview>()
    private var bytes = 0L
    @Volatile var released = false
        private set

    @Synchronized fun add(index: Int, preview: MediaPreview, bounds: Size) {
        val error = when {
            released -> MediaFailure.CANCELLED
            preview.size.width !in 1..bounds.width || preview.size.height !in 1..bounds.height ||
                preview.bytes <= 0L || preview.bytes > maxBytes - bytes -> MediaFailure.MEMORY
            else -> null
        }
        if (error != null) {
            preview.close()
            reject(error)
        }
        bytes += preview.bytes
        images[index] = preview
    }

    @Synchronized fun get(index: Int) = images[index]

    @Synchronized override fun close() {
        if (released) return
        released = true
        images.values.forEach { runCatching { it.close() } }
        images.clear()
        bytes = 0L
    }
}

internal class MediaHandle(
    private val grant: LocalReadGrant,
    private val reader: NativeReader,
    private val selected: () -> Boolean,
    private val maxBytes: Long = MAX_RASTER_BYTES,
) : AutoCloseable {
    val info = reader.info
    private val busy = AtomicBoolean()
    private val generation = AtomicLong()
    private val revision = AtomicLong()
    @Volatile private var terminal: MediaFailure? = null
    private var batch: Material? = null
    private var screen: Material? = null

    init { require(maxBytes in 1..MAX_RASTER_BYTES) }

    fun available(): Boolean {
        if (terminal != null) return false
        if (!runCatching { grant.valid() }.getOrDefault(false)) {
            revoke()
            return false
        }
        return runCatching { selected() }.getOrDefault(false)
    }

    fun capture(requested: List<MediaTarget>, contactSheet: Boolean = false): MediaBatch {
        require(requested.size in 1..MAX_BATCH)
        return decode(requested.toList(), contactSheet, false, generation.get())
    }

    fun show(target: MediaTarget): MediaBatch = decode(listOf(target), false, true, generation.get())

    fun follow(original: Original): MediaBatch {
        if (original.owner !== this || original.generation != generation.get()) reject(MediaFailure.REVOKED)
        return decode(listOf(original.target), false, true, original.generation)
    }

    private fun decode(targets: List<MediaTarget>, sheet: Boolean, viewing: Boolean, ticket: Long): MediaBatch {
        if (!busy.compareAndSet(false, true)) reject(MediaFailure.BUSY)
        val material = Material(maxBytes)
        fun check() {
            if (!available()) reject(terminal ?: MediaFailure.UNAVAILABLE)
            if (ticket != generation.get() || material.released) reject(MediaFailure.CANCELLED)
        }
        val edge = if (viewing) SCREEN_EDGE else THUMB_EDGE
        val items = mutableListOf<Sample>()
        var retained = false
        try {
            check()
            synchronized(this) {
                if (ticket != generation.get()) reject(MediaFailure.CANCELLED)
                if (viewing) { screen?.close(); screen = material } else { batch?.close(); batch = material }
            }
            for ((index, target) in targets.withIndex()) {
                check()
                val item = try {
                    if (!info.permits(target)) reject(MediaFailure.OUT_OF_RANGE)
                    val decoded = reader.decode(target, edge, ::check)
                    if ((target is MediaTarget.Time) != (decoded.actualMs != null) ||
                        decoded.actualMs != null && decoded.actualMs !in 0..checkNotNull(info.durationMs)) {
                        decoded.preview.close()
                        reject(MediaFailure.NO_FRAME)
                    }
                    material.add(index, decoded.preview, Size(edge, edge))
                    check()
                    Sample(index, target, decoded.actualMs, Original(this, ticket, target))
                } catch (problem: MediaProblem) {
                    if (problem.reason in fatal) throw problem
                    Sample(index, target, failure = problem.reason)
                } catch (_: OutOfMemoryError) {
                    Sample(index, target, failure = MediaFailure.MEMORY)
                }
                items.add(item)
                if (item.failure == MediaFailure.MEMORY) {
                    for (remaining in index + 1 until targets.size)
                        items.add(Sample(remaining, targets[remaining], failure = MediaFailure.MEMORY))
                    break
                }
            }
            check()
            val sheetError = when {
                !sheet -> null
                items.any { it.failure == MediaFailure.MEMORY } -> MediaFailure.MEMORY
                items.none { it.original != null } -> MediaFailure.NO_FRAME
                else -> try {
                    val layout = SheetLayout.forCount(items.size)
                    val tiles = items.map { Tile(it.label(), material.get(it.ordinal)) }
                    material.add(-1, reader.sheet(layout, tiles, ::check), layout.size)
                    null
                } catch (problem: MediaProblem) {
                    if (problem.reason in fatal) throw problem
                    problem.reason
                } catch (_: OutOfMemoryError) { MediaFailure.MEMORY }
            }
            check()
            val result = MediaBatch(items.toList(), revision.incrementAndGet(), sheetError, material) {
                available() && generation.get() == ticket && !material.released
            }
            retained = true
            return result
        } catch (issue: MediaProblem) {
            if (issue.reason == MediaFailure.REVOKED || issue.reason == MediaFailure.PROTECTED) revoke()
            throw issue
        } catch (_: SecurityException) {
            revoke()
            reject(MediaFailure.REVOKED)
        } finally {
            if (!retained) material.close()
            busy.set(false)
        }
    }

    @Synchronized fun cancel() {
        generation.incrementAndGet()
        batch?.close()
        screen?.close()
        batch = null
        screen = null
    }

    fun revoke() = retire(MediaFailure.REVOKED)
    override fun close() = retire(MediaFailure.CLOSED)

    @Synchronized private fun retire(reason: MediaFailure) {
        if (terminal != null) return
        terminal = reason
        cancel()
        try { reader.close() } finally { grant.close() }
    }

    private companion object {
        val fatal = setOf(MediaFailure.REVOKED, MediaFailure.PROTECTED, MediaFailure.CLOSED,
            MediaFailure.CANCELLED, MediaFailure.UNAVAILABLE)
    }
}
