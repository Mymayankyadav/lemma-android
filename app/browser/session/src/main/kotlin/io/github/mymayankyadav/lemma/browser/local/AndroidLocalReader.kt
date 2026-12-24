package io.github.mymayankyadav.lemma.browser.local

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import io.github.mymayankyadav.lemma.browser.local.resource.*
import java.io.IOException

/** Drawing and revocation share a lock. Views never retain a published Bitmap or file descriptor. */
internal class NativePixels(private var bitmap: Bitmap?) : MediaPreview {
    override val size = Size(checkNotNull(bitmap).width, checkNotNull(bitmap).height)
    override val bytes = checkNotNull(bitmap).allocationByteCount.toLong()
    @Synchronized fun draw(canvas: Canvas, area: Rect) {
        val image = bitmap ?: return
        val dim = fitSize(size.width, size.height, minOf(maxOf(area.width(), area.height()), SCREEN_EDGE))
        val scale = minOf(area.width().toFloat() / dim.width, area.height().toFloat() / dim.height)
        val width = maxOf(1, (dim.width * scale).toInt())
        val height = maxOf(1, (dim.height * scale).toInt())
        val x = area.left + (area.width() - width) / 2
        val y = area.top + (area.height() - height) / 2
        canvas.drawBitmap(image, null, Rect(x, y, x + width, y + height), Paint(Paint.FILTER_BITMAP_FLAG))
    }
    @Synchronized override fun close() { bitmap?.recycle(); bitmap = null }
}

internal class NativeText(@Volatile var value: String?) : MediaPreview {
    override val size = Size(1, 1)
    override val bytes = maxOf(1L, checkNotNull(value).length * 2L)
    override fun close() { value = null }
}

internal fun asPixels(bitmap: Bitmap, rotation: Int = 0, mirror: Boolean = false): Decoded {
    if (rotation == 0 && !mirror) return Decoded(NativePixels(bitmap))
    try {
        val transform = Matrix().apply {
            postRotate(rotation.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
        return Decoded(NativePixels(upright))
    } finally { bitmap.recycle() }
}

internal class AndroidLocalReader private constructor(
    private val grant: AndroidDocumentGrant, override val info: MediaInfo,
) : NativeReader {
    companion object {
        fun open(grant: AndroidDocumentGrant): AndroidLocalReader {
            val detected = verifiedMime(grant.mime(), grant.bytes(4096))
            val info = when (detected) {
                "application/pdf" -> pdf(grant) { MediaInfo(detected, it.pageCount) }
                "text/plain" -> MediaInfo(detected, text(grant).size)
                "video/mp4", "video/webm" -> inspectVideo(grant, detected)
                else -> {
                    inspectImage(grant, detected)
                    MediaInfo(detected)
                }
            }
            return AndroidLocalReader(grant, info)
        }

        private fun <T> pdf(grant: AndroidDocumentGrant, block: (PdfRenderer) -> T): T {
            val descriptor = grant.descriptor()
            val renderer = try { PdfRenderer(descriptor) } catch (failure: Throwable) {
                descriptor.close()
                if (failure is SecurityException) reject(MediaFailure.PROTECTED)
                throw failure
            }
            return renderer.use(block)
        }

        private fun text(grant: AndroidDocumentGrant): List<String> {
            val bytes = grant.bytes(MAX_TEXT_BYTES + 1)
            return try { textPages(bytes) } finally { bytes.fill(0) }
        }

        private fun inspectImage(grant: AndroidDocumentGrant, mime: String): BitmapFactory.Options {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            grant.descriptor().use { BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) reject(MediaFailure.CORRUPT)
            if (mime != bounds.outMimeType) reject(MediaFailure.MIME_MISMATCH)
            if (bounds.outWidth.toLong() * bounds.outHeight > 64_000_000L) reject(MediaFailure.TOO_LARGE)
            return bounds
        }
    }

    override fun decode(target: MediaTarget, edge: Int, check: () -> Unit): Decoded {
        check()
        if (!info.permits(target)) reject(MediaFailure.OUT_OF_RANGE)
        return try {
            when (target) {
                MediaTarget.Still -> image(edge)
                is MediaTarget.Time -> videoFrame(grant, target.millis, edge, check)
                is MediaTarget.Page -> if (info.kind == MediaKind.TEXT) {
                    val pages = text(grant)
                    if (pages.size != info.pages) reject(MediaFailure.CORRUPT)
                    Decoded(NativeText(pages[target.index]))
                } else pdf(grant) { reader ->
                    if (reader.pageCount != info.pages) reject(MediaFailure.CORRUPT)
                    reader.openPage(target.index).use { page ->
                        check()
                        val size = fitSize(page.width, page.height, edge)
                        val output = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                        try {
                            output.eraseColor(Color.WHITE)
                            page.render(output, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            asPixels(output)
                        } catch (failure: Throwable) { output.recycle(); throw failure }
                    }
                }
            }
        } catch (_: IOException) { reject(MediaFailure.CORRUPT) }
        catch (_: IllegalArgumentException) { reject(MediaFailure.CORRUPT) }
        catch (_: IllegalStateException) { reject(MediaFailure.NO_FRAME) }
    }

    @Suppress("DEPRECATION")
    private fun image(edge: Int): Decoded {
        val bounds = inspectImage(grant, info.mime)
        val orientation = if (info.mime == "image/jpeg") grant.descriptor().use {
            ExifInterface(it.fileDescriptor).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        } else 1
        val rotation = when (orientation) { 3, 4 -> 180; 5, 6 -> 90; 7, 8 -> 270; else -> 0 }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight).toLong() > edge.toLong() * sample) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val pixels = grant.descriptor().use { BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, options) }
            ?: reject(MediaFailure.CORRUPT)
        if (pixels.width > edge || pixels.height > edge || pixels.allocationByteCount > MAX_RASTER_BYTES) {
            pixels.recycle()
            reject(MediaFailure.MEMORY)
        }
        return asPixels(pixels, rotation, orientation in setOf(2, 4, 5, 7))
    }

    override fun sheet(layout: SheetLayout, tiles: List<Tile>, check: () -> Unit): MediaPreview {
        val result = Bitmap.createBitmap(layout.size.width, layout.size.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(result)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 15f }
            for ((index, tile) in tiles.withIndex()) {
                check()
                val x = (index % layout.columns) * THUMB_EDGE
                val y = (index / layout.columns) * (THUMB_EDGE + 32)
                val area = Rect(x, y, x + THUMB_EDGE, y + THUMB_EDGE)
                when (val image = tile.preview) {
                    is NativePixels -> image.draw(canvas, area)
                    is NativeText -> image.value?.take(144)?.chunked(18)?.forEachIndexed { i, line ->
                        canvas.drawText(line, x + 5f, y + (i + 1) * 22f, paint)
                    }
                    else -> canvas.drawText("Unavailable", x + 5f, y + 110f, paint)
                }
                canvas.save()
                canvas.clipRect(x, y + THUMB_EDGE, x + THUMB_EDGE, y + THUMB_EDGE + 32)
                val label = tile.label
                paint.textSize = minOf(15f, (THUMB_EDGE - 10) * 15f / paint.measureText(label).coerceAtLeast(1f))
                canvas.drawText(label, x + 5f, y + THUMB_EDGE + 21f, paint)
                paint.textSize = 15f
                canvas.restore()
            }
            return NativePixels(result)
        } catch (failure: Throwable) { result.recycle(); throw failure }
    }

    override fun close() = Unit
}
