package io.github.mymayankyadav.lemma.browser.local.resource

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal const val MAX_BATCH = 16
internal const val THUMB_EDGE = 224
internal const val SCREEN_EDGE = 1280
internal const val MAX_RASTER_BYTES = 8L * 1024 * 1024
internal const val MAX_TEXT_BYTES = 1024 * 1024

internal enum class MediaKind(val types: Set<String>) {
    PDF(setOf("application/pdf")), TEXT(setOf("text/plain")),
    IMAGE(setOf("image/jpeg", "image/png", "image/webp")), VIDEO(setOf("video/mp4", "video/webm")),
}

internal enum class MediaFailure {
    UNSUPPORTED, MIME_MISMATCH, CORRUPT, PROTECTED, UNSEEKABLE, REVOKED, CLOSED, CANCELLED,
    UNAVAILABLE, OUT_OF_RANGE, TOO_LARGE, MEMORY, BUSY, NO_FRAME, TIMEOUT,
}

internal class MediaProblem(val reason: MediaFailure) : RuntimeException(reason.name)
internal fun reject(reason: MediaFailure): Nothing = throw MediaProblem(reason)

internal data class MediaInfo(
    val mime: String, val pages: Int? = null, val durationMs: Long? = null,
) {
    val kind = MediaKind.entries.singleOrNull { mime in it.types } ?: reject(MediaFailure.UNSUPPORTED)
    init {
        if (kind == MediaKind.PDF || kind == MediaKind.TEXT) {
            if (pages == null || pages !in 1..1_000_000) reject(MediaFailure.CORRUPT)
        } else require(pages == null)
        if (kind == MediaKind.VIDEO) {
            if (durationMs == null || durationMs !in 1..Long.MAX_VALUE / 1000) reject(MediaFailure.UNSEEKABLE)
        } else require(durationMs == null)
    }

    fun first(): MediaTarget = when (kind) {
        MediaKind.IMAGE -> MediaTarget.Still
        MediaKind.VIDEO -> MediaTarget.Time(0)
        else -> MediaTarget.Page(0)
    }

    fun permits(target: MediaTarget): Boolean = when (target) {
        MediaTarget.Still -> kind == MediaKind.IMAGE
        is MediaTarget.Time -> durationMs != null && target.millis in 0 until durationMs
        is MediaTarget.Page -> pages != null && target.index in 0 until pages
    }
}

internal sealed interface MediaTarget {
    data object Still : MediaTarget
    data class Page(val index: Int) : MediaTarget
    data class Time(val millis: Long) : MediaTarget
}

internal fun interval(start: Long, step: Long, count: Int): List<MediaTarget.Time> {
    require(count in 1..MAX_BATCH && start >= 0 && step > 0)
    require(count == 1 || step <= (Long.MAX_VALUE - start) / (count - 1))
    return List(count) { MediaTarget.Time(start + step * it) }
}

/** Sniff before invoking a platform decoder. A provider's extension or declared type alone is insufficient. */
internal fun verifiedMime(declared: String, prefix: ByteArray): String {
    fun starts(value: String, at: Int = 0): Boolean = prefix.size >= value.length + at &&
        value.indices.all { (prefix[it + at].toInt() and 255) == value[it].code }
    val mime = declared.trim().lowercase()
    if (MediaKind.entries.none { mime in it.types }) reject(MediaFailure.UNSUPPORTED)
    val detected = when {
        starts("%PDF-") -> "application/pdf"
        starts("\u00ff\u00d8\u00ff") -> "image/jpeg"
        starts("\u0089PNG\r\n\u001a\n") -> "image/png"
        starts("RIFF") && starts("WEBP", 8) -> "image/webp"
        starts("ftyp", 4) && prefix.size >= 12 -> "video/mp4"
        starts("\u001aE\u00df\u00a3") && prefix.toString(Charsets.ISO_8859_1).contains("webm") -> "video/webm"
        mime == "text/plain" && prefix.none { it == 0.toByte() } -> "text/plain"
        else -> reject(MediaFailure.CORRUPT)
    }
    if (detected != mime) reject(MediaFailure.MIME_MISMATCH)
    return detected
}

internal fun textPages(bytes: ByteArray): List<String> {
    if (bytes.size > MAX_TEXT_BYTES) reject(MediaFailure.TOO_LARGE)
    val text = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { reject(MediaFailure.CORRUPT) }
    if (text.any { it.isISOControl() && it !in "\r\n\t" }) reject(MediaFailure.CORRUPT)
    if (text.isEmpty()) return listOf("")
    val pages = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 4096, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        pages.add(text.substring(start, end))
        start = end
    }
    return pages
}

internal data class Size(val width: Int, val height: Int)
internal fun fitSize(width: Int, height: Int, edge: Int, rotation: Int = 0): Size {
    if (width <= 0 || height <= 0 || edge !in 1..SCREEN_EDGE || rotation !in setOf(0, 90, 180, 270))
        reject(MediaFailure.CORRUPT)
    val scale = minOf(1.0, edge.toDouble() / maxOf(width, height))
    val w = (width * scale).toInt().coerceAtLeast(1)
    val h = (height * scale).toInt().coerceAtLeast(1)
    return if (rotation == 90 || rotation == 270) Size(h, w) else Size(w, h)
}

internal interface MediaPreview : AutoCloseable {
    val size: Size
    val bytes: Long
}

internal data class Decoded(val preview: MediaPreview, val actualMs: Long? = null)
internal interface NativeReader : AutoCloseable {
    val info: MediaInfo
    /** Return only after a page has rendered or a codec has produced a frame with a presentation time. */
    fun decode(target: MediaTarget, edge: Int, check: () -> Unit): Decoded
    fun sheet(layout: SheetLayout, tiles: List<Tile>, check: () -> Unit): MediaPreview
}

internal interface LocalReadGrant : AutoCloseable {
    fun valid(): Boolean
}

internal data class SheetLayout(val columns: Int, val rows: Int) {
    val size = Size(columns * THUMB_EDGE, rows * (THUMB_EDGE + 32))
    init { require(columns in 1..4 && rows in 1..4) }

    companion object {
        fun forCount(count: Int): SheetLayout {
            require(count in 1..MAX_BATCH)
            val columns = minOf(4, count)
            return SheetLayout(columns, (count + columns - 1) / columns)
        }
    }
}
internal data class Tile(val label: String, val preview: MediaPreview?)
