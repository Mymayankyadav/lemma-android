package io.github.mymayankyadav.lemma.browser.local

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.local.resource.*

private const val MAX_PACKET_BYTES = 8 * 1024 * 1024

private inline fun <T> withVideo(
    grant: AndroidDocumentGrant, action: (MediaExtractor, MediaFormat, String, Long) -> T,
): T {
    val extractor = MediaExtractor()
    try {
        grant.descriptor().use { extractor.setDataSource(it.fileDescriptor) }
        if (extractor.drmInitData != null) reject(MediaFailure.PROTECTED)
        val index = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: reject(MediaFailure.UNSUPPORTED)
        val format = extractor.getTrackFormat(index)
        if (format.containsKey("crypto-key") || format.containsKey("crypto-mode")) reject(MediaFailure.PROTECTED)
        val width = format.getInteger(MediaFormat.KEY_WIDTH)
        val height = format.getInteger(MediaFormat.KEY_HEIGHT)
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_VIDEO_PIXELS ||
            format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) &&
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) > MAX_PACKET_BYTES) reject(MediaFailure.TOO_LARGE)
        if (!format.containsKey(MediaFormat.KEY_DURATION)) reject(MediaFailure.UNSEEKABLE)
        val durationUs = format.getLong(MediaFormat.KEY_DURATION)
        if (durationUs < 1000) reject(MediaFailure.UNSEEKABLE)
        val decoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            ?: reject(MediaFailure.UNSUPPORTED)
        extractor.selectTrack(index)
        extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        if (extractor.sampleTime < 0) reject(MediaFailure.UNSEEKABLE)
        if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) reject(MediaFailure.PROTECTED)
        return action(extractor, format, decoder, durationUs)
    } finally { extractor.release() }
}

internal fun inspectVideo(grant: AndroidDocumentGrant, mime: String): MediaInfo =
    withVideo(grant) { _, _, _, duration -> MediaInfo(mime, durationMs = duration / 1000) }

/** Seek to the preceding key frame. A seek acknowledgement or an extractor timestamp never
 * counts as a decoded frame. Use the first actual output at or after the requested position. */
internal fun videoFrame(
    grant: AndroidDocumentGrant, millis: Long, edge: Int, check: () -> Unit,
): Decoded = withVideo(grant) { source, format, name, duration ->
    val requested = Math.multiplyExact(millis, 1000L)
    if (requested !in 0 until duration) reject(MediaFailure.OUT_OF_RANGE)
    val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
    if (rotation !in setOf(0, 90, 180, 270)) reject(MediaFailure.CORRUPT)
    source.seekTo(requested, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    if (source.sampleTime < 0) reject(MediaFailure.UNSEEKABLE)
    format.setInteger(MediaFormat.KEY_ROTATION, 0)
    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
    val codec = MediaCodec.createByCodecName(name)
    try {
        check()
        codec.configure(format, null, null, 0)
        codec.start()
        var ended = false
        val info = MediaCodec.BufferInfo()
        val limit = SystemClock.elapsedRealtime() + 5000L
        repeat(600) {
            check()
            if (SystemClock.elapsedRealtime() >= limit) reject(MediaFailure.TIMEOUT)
            if (!ended) {
                val input = codec.dequeueInputBuffer(5000)
                if (input >= 0) {
                    val buffer = codec.getInputBuffer(input) ?: reject(MediaFailure.NO_FRAME)
                    buffer.clear()
                    val pts = source.sampleTime
                    if (pts >= 0 && (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0)
                        reject(MediaFailure.PROTECTED)
                    val count = if (pts < 0) -1 else source.readSampleData(buffer, 0)
                    if (count < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        ended = true
                    } else {
                        if (count > MAX_PACKET_BYTES) reject(MediaFailure.TOO_LARGE)
                        codec.queueInputBuffer(input, 0, count, pts, 0)
                        source.advance()
                    }
                }
            }
            val output = codec.dequeueOutputBuffer(info, 5000)
            if (output >= 0) {
                try {
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        info.presentationTimeUs in requested..duration) {
                        val image = codec.getOutputImage(output) ?: reject(MediaFailure.UNSUPPORTED)
                        val decoded = image.use { copyFrame(it, edge, rotation, check) }
                        return@withVideo decoded.copy(actualMs = info.presentationTimeUs / 1000L)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) reject(MediaFailure.NO_FRAME)
                } finally { codec.releaseOutputBuffer(output, false) }
            }
        }
        reject(MediaFailure.TIMEOUT)
    } catch (_: MediaCodec.CryptoException) {
        reject(MediaFailure.PROTECTED)
    } finally {
        runCatching { codec.stop() }
        codec.release()
    }
}

private fun copyFrame(image: Image, edge: Int, rotation: Int, check: () -> Unit): Decoded {
    if (image.format != ImageFormat.YUV_420_888 || image.planes.size != 3) reject(MediaFailure.UNSUPPORTED)
    val crop = image.cropRect
    val pixels = FramePixels(image.planes.map { FramePlane(it.buffer, it.rowStride, it.pixelStride) },
        crop.left, crop.top, crop.width(), crop.height(), edge)
    val dim = pixels.size
    val bitmap = Bitmap.createBitmap(dim.width, dim.height, Bitmap.Config.ARGB_8888)
    try {
        pixels.render(check) { y, row -> bitmap.setPixels(row, 0, dim.width, 0, y, dim.width, 1) }
        return asPixels(bitmap, rotation)
    } catch (failure: Throwable) { bitmap.recycle(); throw failure }
}
