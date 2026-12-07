package com.nuaimat.cactus_mirage_live

import android.graphics.ImageFormat
import android.media.Image
import androidx.camera.core.ImageProxy

/** Converts a CameraX YUV_420_888 frame to packed upright RGB24, nearest-neighbor,
 *  honoring rotationDegrees so the RGB matches the upright preview.
 *
 *  Single-threaded use only (the analysis executor): plane/output buffers are
 *  reused across calls, so the returned array must be consumed before the next call.
 *  Returns null for any format other than YUV_420_888 (some devices deliver NV12/NV21
 *  or 10-bit variants, which this converter cannot read).
 */
object FrameConverter {

    private var yArr = ByteArray(0)
    private var uArr = ByteArray(0)
    private var vArr = ByteArray(0)
    private var outArr = ByteArray(0)

    private fun readPlaneCached(p: Image.Plane, cache: ByteArray): ByteArray {
        val buf = p.buffer.duplicate()
        val n = buf.remaining()
        val arr = if (cache.size >= n) cache else ByteArray(n)
        buf.get(arr, 0, n)
        return arr
    }

    /** mirror: flip horizontally so the frame matches CameraX's mirrored selfie preview. */
    fun toUprightRgb(proxy: ImageProxy, rot: Int, dstW: Int, dstH: Int, mirror: Boolean = false): ByteArray? {
        val img = proxy.image ?: return null
        if (img.format != ImageFormat.YUV_420_888 || img.planes.size < 3) return null
        val planes = img.planes
        val yRaw = readPlaneCached(planes[0], yArr).also { yArr = it }
        val uRaw = readPlaneCached(planes[1], uArr).also { uArr = it }
        val vRaw = readPlaneCached(planes[2], vArr).also { vArr = it }
        val yStride = planes[0].rowStride; val yPixel = planes[0].pixelStride
        val uStride = planes[1].rowStride; val uPixel = planes[1].pixelStride
        val vStride = planes[2].rowStride; val vPixel = planes[2].pixelStride

        val srcW = proxy.width
        val srcH = proxy.height
        val swap = rot == 90 || rot == 270
        val upW = if (swap) srcH else srcW
        val upH = if (swap) srcW else srcH

        val need = dstW * dstH * 3
        val out = if (outArr.size >= need) outArr else ByteArray(need)
        outArr = out
        var idx = 0
        val uxMax = upW - 1
        val uyMax = upH - 1
        val dxDiv = (dstW - 1).coerceAtLeast(1)
        val dyDiv = (dstH - 1).coerceAtLeast(1)

        for (dy in 0 until dstH) {
            val uy = dy * uyMax / dyDiv
            for (dx in 0 until dstW) {
                var ux = dx * uxMax / dxDiv
                if (mirror) ux = uxMax - ux   // match the mirrored front-camera preview
                val sx: Int
                val sy: Int
                when (rot) {
                    90 -> { sx = uy; sy = srcH - 1 - ux }
                    180 -> { sx = srcW - 1 - ux; sy = srcH - 1 - uy }
                    270 -> { sx = srcW - 1 - uy; sy = ux }
                    else -> { sx = ux; sy = uy }
                }
                val yv = yRaw[sy * yStride + sx * yPixel].toInt() and 0xFF
                val uvRow = sy shr 1
                val uvCol = sx shr 1
                val u = uRaw[uvRow * uStride + uvCol * uPixel].toInt() and 0xFF
                val v = vRaw[uvRow * vStride + uvCol * vPixel].toInt() and 0xFF

                var r = yv + ((1.403f * (v - 128)).toInt())
                var g = yv - ((0.344f * (u - 128) + 0.714f * (v - 128)).toInt())
                var b = yv + ((1.773f * (u - 128)).toInt())
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255
                out[idx++] = r.toByte()
                out[idx++] = g.toByte()
                out[idx++] = b.toByte()
            }
        }
        return out
    }
}