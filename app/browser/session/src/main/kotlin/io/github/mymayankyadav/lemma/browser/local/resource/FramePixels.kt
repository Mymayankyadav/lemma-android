package io.github.mymayankyadav.lemma.browser.local.resource

import java.nio.ByteBuffer

internal const val MAX_VIDEO_PIXELS = 4_194_304L

/** Codec planes can have separate row padding, pixel strides and nonzero buffer positions. */
internal class FramePlane(source: ByteBuffer, private val rowStride: Int, private val pixelStride: Int) {
    private val data = source.asReadOnlyBuffer()

    fun sample(x: Int, y: Int): Int {
        if (rowStride <= 0 || pixelStride <= 0 || x < 0 || y < 0) reject(MediaFailure.CORRUPT)
        val col = x.toLong() * pixelStride
        val offset = data.position().toLong() + y.toLong() * rowStride + col
        if (col >= rowStride || offset !in 0 until data.limit().toLong()) reject(MediaFailure.CORRUPT)
        return data.get(offset.toInt()).toInt() and 255
    }
}

/** Convert only requested display pixels. Never materialize a full-size RGB copy of the video. */
internal class FramePixels(
    private val planes: List<FramePlane>,
    private val left: Int, private val top: Int, private val width: Int, private val height: Int,
    edge: Int,
) {
    val size = fitSize(width, height, edge)

    init {
        if (planes.size != 3 || left < 0 || top < 0 || width > Int.MAX_VALUE - left || height > Int.MAX_VALUE - top)
            reject(MediaFailure.CORRUPT)
        if (width.toLong() * height > MAX_VIDEO_PIXELS) reject(MediaFailure.TOO_LARGE)
    }

    fun render(check: () -> Unit, consume: (Int, IntArray) -> Unit) {
        val row = IntArray(size.width)
        try {
            for (j in 0 until size.height) {
                if ((j and 15) == 0) check()
                val y = top + (j.toLong() * height / size.height).toInt()
                for (i in row.indices) {
                    val x = left + (i.toLong() * width / size.width).toInt()
                    val luminance = 298 * (planes[0].sample(x, y) - 16).coerceAtLeast(0)
                    val u = planes[1].sample(x / 2, y / 2) - 128
                    val v = planes[2].sample(x / 2, y / 2) - 128
                    fun channel(offset: Int) = ((luminance + offset + 128) shr 8).coerceIn(0, 255)
                    row[i] = (255 shl 24) or (channel(409 * v) shl 16) or
                        (channel(-100 * u - 208 * v) shl 8) or channel(516 * u)
                }
                consume(j, row)
            }
            check()
        } finally { row.fill(0) }
    }
}
