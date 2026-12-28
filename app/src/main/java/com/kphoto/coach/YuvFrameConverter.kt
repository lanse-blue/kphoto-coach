package com.kphoto.coach

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image

/**
 * Converts a Camera2 YUV_420_888 frame directly into an upright ARGB bitmap.
 * Rotation is folded into the destination coordinates so only one copy is made.
 */
object YuvFrameConverter {
    // createBitmap copies the colors; the camera thread can reuse its scratch space.
    private val scratch = ThreadLocal<IntArray>()

    fun toUprightBitmap(image: Image, rotationDegrees: Int): Bitmap {
        require(image.format == ImageFormat.YUV_420_888) { "unsupported image format" }
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val uRow = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPix = vPlane.pixelStride

        val rot = ((rotationDegrees % 360) + 360) % 360
        val outW = if (rot == 0 || rot == 180) w else h
        val outH = if (rot == 0 || rot == 180) h else w
        val pixels = scratch.get()?.takeIf { it.size >= outW * outH }
            ?: IntArray(outW * outH).also { scratch.set(it) }
        val rScale = 1.402f
        val gUScale = 0.344136f
        val gVScale = 0.714136f
        val bUScale = 1.772f

        var y = 0
        while (y < h) {
            val yBase = y * yRow
            val uvBase = (y / 2)
            val uBase = uvBase * uRow
            val vBase = uvBase * vRow
            var x = 0
            while (x < w) {
                val yv = yBuf.get(yBase + x * yPix).toInt() and 0xFF
                val uvx = x / 2
                val u = (uBuf.get(uBase + uvx * uPix).toInt() and 0xFF) - 128
                val v = (vBuf.get(vBase + uvx * vPix).toInt() and 0xFF) - 128
                val r = (yv + rScale * v).toInt().coerceIn(0, 255)
                val g = (yv - gUScale * u - gVScale * v).toInt().coerceIn(0, 255)
                val b = (yv + bUScale * u).toInt().coerceIn(0, 255)
                val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                when (rot) {
                    90 -> pixels[x * outW + (h - 1 - y)] = color
                    180 -> pixels[(h - 1 - y) * outW + (w - 1 - x)] = color
                    270 -> pixels[(w - 1 - x) * outW + y] = color
                    else -> pixels[y * outW + x] = color
                }
                x++
            }
            y++
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
    }
}
