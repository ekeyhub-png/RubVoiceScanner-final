package com.qin.rubscanner

import android.content.Context
import android.os.SystemClock
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer

enum class ShapeStatus {
    /** Купюра целиком в кадре: 4 угла, можно выпрямить. */
    FULL,
    /** Купюра касается края кадра — видна лишь часть, режем видимый полигон. */
    PARTIAL,
    /** Купюры на кадре нет (рука, ТВ, стол, фон). */
    NONE,
    /** OpenCV или модель контура не загрузились. */
    UNAVAILABLE
}

data class PtF(val x: Float, val y: Float)

data class ShapeResult(
    val status: ShapeStatus,
    /** FULL: 4 угла (по кругу). PARTIAL: полигон видимой части. */
    val corners: List<PtF> = emptyList(),
    val areaRatio: Float = 0f,
    val frameW: Int = 0,
    val frameH: Int = 0,
    val elapsedMs: Long = 0L
) {
    val valid: Boolean get() = status == ShapeStatus.FULL || status == ShapeStatus.PARTIAL
}

/**
 * Нейросетевой контур купюры: TFLite-сегментатор выдаёт маску купюры на кадре 480x640,
 * из маски строится полигон (FULL / PARTIAL) для выпрямления кропа и ORB-верификации.
 */
class ContourSegmenter(context: Context) {

    companion object {
        private const val MODEL_FILE = "contour_model_fp16.tflite"
        private const val IN_W = 192          // вход модели: кадр 480x640 * 0.4
        private const val IN_H = 256
        private const val MASK_W = 48         // выход модели: кадр / 10
        private const val MASK_H = 64
        private const val MASK_THRESHOLD = 0.5f
        private const val MIN_AREA_RATIO = 0.05f  // меньше 5% кадра — считаем, что купюры нет

        private val openCvReady: Boolean by lazy {
            val ok = try {
                OpenCVLoader.initLocal()
            } catch (t: Throwable) {
                android.util.Log.e("RubScanner", "OpenCV initLocal error", t)
                false
            }
            android.util.Log.i("RubScanner", "OpenCV initLocal=$ok")
            ok
        }
    }

    private val interpreter: Interpreter?
    private val inputBuffer = ByteBuffer.allocateDirect(IN_H * IN_W * 3 * 4)
    private val outputArray = Array(1) { Array(MASK_H) { Array(MASK_W) { FloatArray(1) } } }

    var initError: String? = null
        private set

    val isAvailable: Boolean get() = openCvReady && interpreter != null

    init {
        inputBuffer.order(java.nio.ByteOrder.nativeOrder())
        interpreter = try {
            val model = FileUtil.loadMappedFile(context, MODEL_FILE)
            Interpreter(model, Interpreter.Options().apply { setNumThreads(4) })
        } catch (t: Throwable) {
            initError = "${t.javaClass.simpleName}: ${t.message}"
            android.util.Log.e("RubScanner", "ContourSegmenter init error: $initError", t)
            null
        }
        android.util.Log.i("RubScanner", "ContourSegmenter available=$isAvailable error=$initError")
    }

    fun detect(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int
    ): ShapeResult {
        val start = SystemClock.elapsedRealtime()
        val model = interpreter
        if (!openCvReady || model == null) return ShapeResult(ShapeStatus.UNAVAILABLE, elapsedMs = 0L)

        var rgba: Mat? = null
        var rgb: Mat? = null
        var small: Mat? = null
        var maskMat: Mat? = null
        try {
            rgba = FrameMats.orientedRgba(buffer, width, height, rowStride, pixelStride, rotationDegrees)
                ?: return ShapeResult(ShapeStatus.NONE)
            val ow = rgba.cols()
            val oh = rgba.rows()
            if (ow < 32 || oh < 32) return ShapeResult(ShapeStatus.NONE, frameW = ow, frameH = oh)

            // 1. Кадр -> вход модели [1,256,192,3] float RGB 0..255
            rgb = Mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            small = Mat()
            Imgproc.resize(rgb, small, Size(IN_W.toDouble(), IN_H.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            val bytes = ByteArray(IN_W * IN_H * 3)
            small.get(0, 0, bytes)
            inputBuffer.rewind()
            val fb = inputBuffer.asFloatBuffer()
            for (b in bytes) fb.put((b.toInt() and 0xFF).toFloat())
            inputBuffer.rewind()

            // 2. Маска [1,64,48,1] -> бинарная карта
            model.run(inputBuffer, outputArray)
            val maskBytes = ByteArray(MASK_W * MASK_H)
            var area = 0
            var touchesBorder = false
            for (y in 0 until MASK_H) {
                val row = outputArray[0][y]
                for (x in 0 until MASK_W) {
                    if (row[x][0] >= MASK_THRESHOLD) {
                        maskBytes[y * MASK_W + x] = 255.toByte()
                        area++
                        if (x == 0 || y == 0 || x == MASK_W - 1 || y == MASK_H - 1) touchesBorder = true
                    }
                }
            }
            val areaRatio = area.toFloat() / (MASK_W * MASK_H)
            if (areaRatio < MIN_AREA_RATIO) {
                return ShapeResult(ShapeStatus.NONE, areaRatio = areaRatio, frameW = ow, frameH = oh,
                    elapsedMs = SystemClock.elapsedRealtime() - start)
            }

            // 3. Полигон из маски (выпуклая оболочка + упрощение) в координатах кадра
            maskMat = Mat(MASK_H, MASK_W, CvType.CV_8UC1)
            maskMat.put(0, 0, maskBytes)
            val contours = ArrayList<MatOfPoint>()
            val hierarchy = Mat()
            Imgproc.findContours(maskMat, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            hierarchy.release()
            val largest = contours.maxByOrNull { Imgproc.contourArea(it) }
            if (largest == null) {
                for (c in contours) c.release()
                return ShapeResult(ShapeStatus.NONE, areaRatio = areaRatio, frameW = ow, frameH = oh,
                    elapsedMs = SystemClock.elapsedRealtime() - start)
            }
            val contourArea = Imgproc.contourArea(largest).toFloat() / (MASK_W * MASK_H)
            val pts = largest.toArray()
            for (c in contours) c.release()
            if (contourArea < MIN_AREA_RATIO || pts.size < 3) {
                return ShapeResult(ShapeStatus.NONE, areaRatio = contourArea, frameW = ow, frameH = oh,
                    elapsedMs = SystemClock.elapsedRealtime() - start)
            }

            val sx = ow.toFloat() / MASK_W
            val sy = oh.toFloat() / MASK_H
            val mp = MatOfPoint(*pts)
            val hullIdx = MatOfInt()
            Imgproc.convexHull(mp, hullIdx)
            mp.release()
            val hullPts = hullIdx.toArray().map { idx ->
                val p = pts[idx]
                PtF(((p.x + 0.5) * sx).toFloat(), ((p.y + 0.5) * sy).toFloat())
            }
            val hullMat = MatOfPoint2f(*hullPts.map { Point(it.x.toDouble(), it.y.toDouble()) }.toTypedArray())
            val perimeter = Imgproc.arcLength(hullMat, true)

            // FULL: ищем 4 угла; если не вышло или купюра касается края — PARTIAL с полигоном.
            var quad: List<PtF>? = null
            if (!touchesBorder) {
                var eps = 0.02
                while (eps <= 0.12 + 1e-6) {
                    val approx = MatOfPoint2f()
                    Imgproc.approxPolyDP(hullMat, approx, eps * perimeter, true)
                    val ap = approx.toArray()
                    approx.release()
                    if (ap.size == 4) {
                        quad = ap.map { PtF(it.x.toFloat(), it.y.toFloat()) }
                        break
                    }
                    if (ap.size < 4) break
                    eps += 0.01
                }
            }
            hullIdx.release(); hullMat.release()

            if (quad != null) {
                return ShapeResult(ShapeStatus.FULL, corners = quad, areaRatio = contourArea,
                    frameW = ow, frameH = oh, elapsedMs = SystemClock.elapsedRealtime() - start)
            }
            val poly = simplifyPolygon(hullPts, perimeter)
            if (poly.size < 3) {
                return ShapeResult(ShapeStatus.NONE, areaRatio = contourArea, frameW = ow, frameH = oh,
                    elapsedMs = SystemClock.elapsedRealtime() - start)
            }
            return ShapeResult(ShapeStatus.PARTIAL, corners = poly, areaRatio = contourArea,
                frameW = ow, frameH = oh, elapsedMs = SystemClock.elapsedRealtime() - start)
        } catch (t: Throwable) {
            android.util.Log.e("RubScanner", "ContourSegmenter error: ${t.javaClass.simpleName}: ${t.message}", t)
            return ShapeResult(ShapeStatus.NONE, elapsedMs = SystemClock.elapsedRealtime() - start)
        } finally {
            safeRelease(maskMat)
            safeRelease(small)
            safeRelease(rgb)
            safeRelease(rgba)
        }
    }

    private fun simplifyPolygon(hull: List<PtF>, perimeter: Double): List<PtF> {
        if (hull.size <= 4) return hull
        val mat = MatOfPoint2f(*hull.map { Point(it.x.toDouble(), it.y.toDouble()) }.toTypedArray())
        try {
            for (eps in doubleArrayOf(0.02, 0.03, 0.04, 0.05, 0.07)) {
                val approx = MatOfPoint2f()
                Imgproc.approxPolyDP(mat, approx, eps * perimeter, true)
                val ap = approx.toArray()
                approx.release()
                if (ap.size >= 3 && ap.size <= 8) return ap.map { PtF(it.x.toFloat(), it.y.toFloat()) }
            }
            return hull
        } finally {
            mat.release()
        }
    }

    private fun safeRelease(m: Mat?) {
        try { m?.release() } catch (_: Throwable) {}
    }
}

/**
 * Общие операции с сырым RGBA-буфером камеры через OpenCV.
 */
object FrameMats {
    /**
     * Возвращает ориентированный (повёрнутый по rotationDegrees) RGBA Mat.
     * Вызывающий обязан вызвать release() у результата.
     */
    fun orientedRgba(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int
    ): Mat? {
        if (width <= 0 || height <= 0 || pixelStride != 4 || rowStride < width * 4) return null
        val bytesPerRow = width * 4
        val requiredBytes = (height - 1) * rowStride + bytesPerRow
        if (buffer.capacity() < requiredBytes) return null
        return try {
            val src: Mat = if (rowStride == bytesPerRow) {
                val dup = buffer.duplicate()
                dup.rewind()
                // OpenCV Mat(..., ByteBuffer) принимает только прямой (direct) буфер.
                val directDup = if (dup.isDirect) dup else {
                    ByteBuffer.allocateDirect(dup.remaining()).also { d ->
                        d.put(dup)
                        d.rewind()
                    }
                }
                Mat(height, width, CvType.CV_8UC4, directDup)
            } else {
                val mat = Mat(height, width, CvType.CV_8UC4)
                val row = ByteArray(bytesPerRow)
                val dup = buffer.duplicate()
                dup.rewind()
                for (y in 0 until height) {
                    val off = y * rowStride
                    for (i in 0 until bytesPerRow) row[i] = dup.get(off + i)
                    mat.put(y, 0, row)
                }
                mat
            }
            val rot = ((rotationDegrees % 360) + 360) % 360
            val out = Mat()
            when (rot) {
                90 -> Core.rotate(src, out, Core.ROTATE_90_CLOCKWISE)
                180 -> Core.rotate(src, out, Core.ROTATE_180)
                270 -> Core.rotate(src, out, Core.ROTATE_90_COUNTERCLOCKWISE)
                else -> src.copyTo(out)
            }
            try { src.release() } catch (_: Throwable) {}
            out
        } catch (_: Throwable) {
            null
        }
    }
}
