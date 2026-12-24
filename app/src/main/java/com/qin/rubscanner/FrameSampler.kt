package com.qin.rubscanner

import java.nio.ByteBuffer

/**
 * За один проход превращает RGBA-кадр из ImageProxy в плоский RGB float-массив [0..255]
 * размера outSize x outSize: поворот (rotationDegrees) и масштабирование с билинейной
 * интерполяцией выполняются вместе, без промежуточных Bitmap и без аллокаций на кадр.
 */
class FrameSampler(private val outSize: Int) {

    private val mapX = FloatArray(outSize)
    private val mapY = FloatArray(outSize)
    private var swappedAxes = false
    private var cachedWidth = -1
    private var cachedHeight = -1
    private var cachedRotation = -1

    fun sample(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int,
        out: FloatArray
    ) {
        if (width <= 0 || height <= 0 || pixelStride < 3) return
        if (out.size != outSize * outSize * 3) return

        val rotation = ((rotationDegrees % 360) + 360) % 360
        if (width != cachedWidth || height != cachedHeight || rotation != cachedRotation) {
            rebuildMaps(width, height, rotation)
            cachedWidth = width
            cachedHeight = height
            cachedRotation = rotation
        }

        val n = outSize
        val maxX = (width - 1).toFloat()
        val maxY = (height - 1).toFloat()
        val w = width
        val h = height
        var outIdx = 0

        for (oy in 0 until n) {
            val fromY = mapY[oy]
            for (ox in 0 until n) {
                val rx = if (swappedAxes) fromY else mapX[ox]
                val ry = if (swappedAxes) mapX[ox] else fromY

                val fx = if (rx < 0f) 0f else if (rx > maxX) maxX else rx
                val fy = if (ry < 0f) 0f else if (ry > maxY) maxY else ry

                val ix = fx.toInt()
                val iy = fy.toInt()
                val ix1 = if (ix < w - 1) ix + 1 else ix
                val iy1 = if (iy < h - 1) iy + 1 else iy
                val dx = fx - ix
                val dy = fy - iy
                val w00 = (1f - dx) * (1f - dy)
                val w10 = dx * (1f - dy)
                val w01 = (1f - dx) * dy
                val w11 = dx * dy

                val row0 = iy * rowStride
                val row1 = iy1 * rowStride
                val o00 = row0 + ix * pixelStride
                val o10 = row0 + ix1 * pixelStride
                val o01 = row1 + ix * pixelStride
                val o11 = row1 + ix1 * pixelStride

                val r = (buffer.get(o00).toInt() and 0xFF) * w00 +
                    (buffer.get(o10).toInt() and 0xFF) * w10 +
                    (buffer.get(o01).toInt() and 0xFF) * w01 +
                    (buffer.get(o11).toInt() and 0xFF) * w11
                val g = (buffer.get(o00 + 1).toInt() and 0xFF) * w00 +
                    (buffer.get(o10 + 1).toInt() and 0xFF) * w10 +
                    (buffer.get(o01 + 1).toInt() and 0xFF) * w01 +
                    (buffer.get(o11 + 1).toInt() and 0xFF) * w11
                val b = (buffer.get(o00 + 2).toInt() and 0xFF) * w00 +
                    (buffer.get(o10 + 2).toInt() and 0xFF) * w10 +
                    (buffer.get(o01 + 2).toInt() and 0xFF) * w01 +
                    (buffer.get(o11 + 2).toInt() and 0xFF) * w11

                out[outIdx] = r
                out[outIdx + 1] = g
                out[outIdx + 2] = b
                outIdx += 3
            }
        }
    }

    private fun rebuildMaps(w: Int, h: Int, rotation: Int) {
        val n = outSize
        swappedAxes = rotation == 90 || rotation == 270
        for (i in 0 until n) {
            val u = (i + 0.5f) / n
            when (rotation) {
                90 -> {
                    // rawY от outX, rawX от outY
                    mapX[i] = (1f - u) * h - 0.5f
                    mapY[i] = u * w - 0.5f
                }
                180 -> {
                    mapX[i] = (1f - u) * w - 0.5f
                    mapY[i] = (1f - u) * h - 0.5f
                }
                270 -> {
                    // rawY от outX, rawX от outY
                    mapX[i] = u * h - 0.5f
                    mapY[i] = (1f - u) * w - 0.5f
                }
                else -> {
                    mapX[i] = u * w - 0.5f
                    mapY[i] = u * h - 0.5f
                }
            }
        }
    }
}
