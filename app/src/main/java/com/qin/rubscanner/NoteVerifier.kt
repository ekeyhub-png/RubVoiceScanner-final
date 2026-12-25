package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.DMatch
import org.opencv.core.KeyPoint
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class VerifyClassScore(
    val label: String,
    val inliers: Int,
    val color: Float,
    val score: Float
)

data class VerifyOutcome(
    val scores: Map<String, VerifyClassScore>,
    val bestLabel: String?,
    val secondLabel: String?,
    val bestInliers: Int,
    val secondInliers: Int,
    val elapsedMs: Long,
    val cropW: Int,
    val cropH: Int
) {
    fun inliers(label: String): Int = scores[label]?.inliers ?: 0
    fun color(label: String): Float = scores[label]?.color ?: 0f
}

/**
 * Вторая ступень проверки: цвет (хроматическая гистограмма) + совпадение фрагментов
 * рисунка с эталонами ЦБ (ORB-дескрипторы + RANSAC-гомография).
 * Используется только на кадрах с уверенностью ниже порога и при найденной форме купюры.
 */
class NoteVerifier(private val context: Context) {

    companion object {
        private const val REF_DIR = "refs"
        private const val WARP_WIDTH = 384
        private const val HIST_SIZE = 16
        private const val ORB_FEATURES = 400
        private const val RATIO_TEST = 0.78f
        private const val MIN_GOOD_MATCHES = 5
        private const val RANSAC_REPROJ = 4.0
        private const val MIN_INLIERS = 6
    }

    private data class RefEntry(
        val label: String,
        val side: String,
        val hist: FloatArray,
        val pts: Array<Point>,
        val descriptors: Mat
    )

    @Volatile
    var ready: Boolean = false
        private set
    @Volatile
    var initError: String? = null
        private set

    private val refs = ArrayList<RefEntry>()
    private var orb: ORB? = null
    private var matcher: BFMatcher? = null

    /** Загружает эталоны и считает дескрипторы. Вызывать один раз в фоновом потоке. */
    fun load() {
        if (ready) return
        try {
            orb = ORB.create(ORB_FEATURES)
            matcher = BFMatcher.create(Core.NORM_HAMMING, false)
            val names = context.assets.list(REF_DIR)?.filter { it.endsWith(".jpg", true) }?.sorted() ?: emptyList()
            if (names.isEmpty()) {
                initError = "нет эталонов в assets/$REF_DIR"
                return
            }
            for (name in names) {
                val base = name.removeSuffix(".jpg")
                val side = when {
                    base.endsWith("_av") -> "av"
                    base.endsWith("_rv") -> "rv"
                    else -> continue
                }
                val label = base.removeSuffix("_$side")
                val bitmap = context.assets.open("$REF_DIR/$name").use { BitmapFactory.decodeStream(it) }
                    ?: continue
                val rgba = Mat()
                val bgr = Mat()
                val gray = Mat()
                try {
                    Utils.bitmapToMat(bitmap, rgba)
                    Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
                    Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
                    val hist = computeColorHistogram(bgr, null)
                    val kp = MatOfKeyPoint()
                    val desc = Mat()
                    val emptyMask = Mat()
                    try {
                        orb?.detectAndCompute(gray, emptyMask, kp, desc)
                    } finally {
                        emptyMask.release()
                    }
                    if (desc.empty()) { kp.release(); desc.release(); continue }
                    val points = kp.toArray().map { it.pt }.toTypedArray()
                    kp.release()
                    refs.add(RefEntry(label, side, hist, points, desc))
                } finally {
                    rgba.release(); bgr.release(); gray.release()
                    bitmap.recycle()
                }
            }
            ready = refs.isNotEmpty()
            if (!ready && initError == null) initError = "эталоны не загружены"
            Log.i("RubScanner", "NoteVerifier loaded=${refs.size} ready=$ready error=$initError")
        } catch (t: Throwable) {
            initError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e("RubScanner", "NoteVerifier init error", t)
        }
    }

    /**
     * Проверка текущего кадра: буфер RGBA из ImageProxy, найденная форма купюры.
     * Возвращает null, если эталоны не готовы или форму вырезать не удалось.
     */
    fun verifyFrame(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int,
        shape: ShapeResult
    ): VerifyOutcome? {
        if (!ready || !shape.valid) return null
        val rgba = FrameMats.orientedRgba(buffer, width, height, rowStride, pixelStride, rotationDegrees) ?: return null
        try {
            val bgr = Mat()
            try {
                Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
                return when (shape.status) {
                    ShapeStatus.FULL -> {
                        val crop = warpFullQuad(bgr, shape.corners) ?: return null
                        try {
                            verifyCrop(crop.first, crop.second)
                        } finally {
                            crop.first.release(); crop.second.release()
                        }
                    }
                    ShapeStatus.PARTIAL -> {
                        val crop = cropPartial(bgr, shape.corners) ?: return null
                        try {
                            verifyCrop(crop.first, crop.second)
                        } finally {
                            crop.first.release(); crop.second.release()
                        }
                    }
                    else -> null
                }
            } finally {
                bgr.release()
            }
        } catch (_: Throwable) {
            return null
        } finally {
            rgba.release()
        }
    }

    /** Вырезает полную купюру перспективным выпрямлением в прямоугольник. */
    private fun warpFullQuad(bgr: Mat, cornersIn: List<PtF>): Pair<Mat, Mat>? {
        if (cornersIn.size != 4) return null
        val ordered = orderCorners(cornersIn)
        val tl = ordered[0]; val tr = ordered[1]; val br = ordered[2]; val bl = ordered[3]
        val widthPx = max(dist(tl, tr), dist(bl, br))
        val heightPx = max(dist(tl, bl), dist(tr, br))
        if (widthPx < 12f || heightPx < 12f) return null
        val aspect = (widthPx / heightPx).coerceIn(0.5f, 4.0f)
        val outW = WARP_WIDTH
        val outH = (outW / aspect).roundToInt().coerceIn(96, WARP_WIDTH)

        val src = MatOfPoint2f(
            Point(tl.x.toDouble(), tl.y.toDouble()),
            Point(tr.x.toDouble(), tr.y.toDouble()),
            Point(br.x.toDouble(), br.y.toDouble()),
            Point(bl.x.toDouble(), bl.y.toDouble())
        )
        val dst = MatOfPoint2f(
            Point(0.0, 0.0), Point(outW.toDouble(), 0.0),
            Point(outW.toDouble(), outH.toDouble()), Point(0.0, outH.toDouble())
        )
        val m = Imgproc.getPerspectiveTransform(src, dst)
        val warped = Mat()
        Imgproc.warpPerspective(bgr, warped, m, Size(outW.toDouble(), outH.toDouble()), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE, Scalar(0.0))
        m.release(); src.release(); dst.release()
        val mask = Mat(outH, outW, CvType.CV_8UC1, Scalar(255.0))
        return Pair(warped, mask)
    }

    /** Вырезает видимую часть частично попавшей в кадр купюры по её полигону. */
    private fun cropPartial(bgr: Mat, polygonIn: List<PtF>): Pair<Mat, Mat>? {
        if (polygonIn.size < 3) return null
        val cols = bgr.cols(); val rows = bgr.rows()
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (p in polygonIn) {
            minX = min(minX, p.x); minY = min(minY, p.y)
            maxX = max(maxX, p.x); maxY = max(maxY, p.y)
        }
        val x0 = minX.coerceIn(0f, (cols - 1).toFloat()).toInt()
        val y0 = minY.coerceIn(0f, (rows - 1).toFloat()).toInt()
        val x1 = maxX.coerceIn(0f, cols.toFloat()).toInt().coerceAtLeast(x0 + 1).coerceAtMost(cols)
        val y1 = maxY.coerceIn(0f, rows.toFloat()).toInt().coerceAtLeast(y0 + 1).coerceAtMost(rows)
        val w = x1 - x0; val h = y1 - y0
        if (w < 16 || h < 16) return null

        val cropRect = org.opencv.core.Rect(x0, y0, w, h)
        validateRect(cropRect, cols, rows) ?: return null
        val crop = Mat(bgr, cropRect).clone()
        val shifted = polygonIn.map { Point((it.x - x0).toDouble(), (it.y - y0).toDouble()) }
        val mask = Mat(h, w, CvType.CV_8UC1, Scalar(0.0))
        Imgproc.fillConvexPoly(mask, MatOfPoint(*shifted.toTypedArray()), Scalar(255.0))

        // Приводим к разумному размеру для ORB.
        val scale = min(1.0, WARP_WIDTH.toDouble() / max(w, h))
        if (scale < 0.999) {
            val nw = max(16, (w * scale).roundToInt())
            val nh = max(16, (h * scale).roundToInt())
            val resizedCrop = Mat(); val resizedMask = Mat()
            Imgproc.resize(crop, resizedCrop, Size(nw.toDouble(), nh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.resize(mask, resizedMask, Size(nw.toDouble(), nh.toDouble()), 0.0, 0.0, Imgproc.INTER_NEAREST)
            crop.release(); mask.release()
            return Pair(resizedCrop, resizedMask)
        }
        return Pair(crop, mask)
    }

    private fun validateRect(r: org.opencv.core.Rect, cols: Int, rows: Int): org.opencv.core.Rect? {
        if (r.x < 0 || r.y < 0 || r.width <= 0 || r.height <= 0) return null
        if (r.x + r.width > cols || r.y + r.height > rows) return null
        return r
    }

    private fun verifyCrop(bgr: Mat, mask: Mat): VerifyOutcome? {
        val start = SystemClock.elapsedRealtime()
        val orbLocal = orb ?: return null
        val matcherLocal = matcher ?: return null
        if (bgr.empty() || mask.empty()) return null

        val liveHist = computeColorHistogram(bgr, mask)
        val gray = Mat()
        val kp = MatOfKeyPoint()
        val desc = Mat()
        try {
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
            orbLocal.detectAndCompute(gray, mask, kp, desc)
            if (desc.empty() || desc.rows() < 4) {
                return VerifyOutcome(emptyMap(), null, null, 0, 0, SystemClock.elapsedRealtime() - start, bgr.cols(), bgr.rows())
            }
            val liveKp = kp.toArray()
            val livePts = Array(liveKp.size) { liveKp[it].pt }
            val liveDesc = desc

            val inliersByLabel = HashMap<String, Int>()
            val colorByLabel = HashMap<String, Float>()
            val knnOut = ArrayList<MatOfDMatch>(2)
            for (ref in refs) {
                val color = histIntersection(liveHist, ref.hist)
                val prevColor = colorByLabel[ref.label] ?: 0f
                if (color > prevColor) colorByLabel[ref.label] = color
                val inl = matchInliers(liveDesc, livePts, ref, matcherLocal, knnOut)
                val prevInl = inliersByLabel[ref.label] ?: 0
                if (inl > prevInl) inliersByLabel[ref.label] = inl
            }
            var bestLabel: String? = null
            var secondLabel: String? = null
            var bestInl = -1; var secondInl = -1
            val scores = HashMap<String, VerifyClassScore>()
            for (label in inliersByLabel.keys) {
                val inl = inliersByLabel[label] ?: 0
                val color = colorByLabel[label] ?: 0f
                val normM = ((inl - MIN_INLIERS) / 24f).coerceIn(0f, 1f)
                val score = 0.7f * normM + 0.3f * color
                scores[label] = VerifyClassScore(label, inl, color, score)
                if (inl > bestInl || (inl == bestInl && color > (colorByLabel[bestLabel] ?: 0f))) {
                    secondInl = bestInl; secondLabel = bestLabel
                    bestInl = inl; bestLabel = label
                } else if (inl > secondInl) {
                    secondInl = inl; secondLabel = label
                }
            }
            return VerifyOutcome(
                scores = scores,
                bestLabel = bestLabel,
                secondLabel = secondLabel,
                bestInliers = max(0, bestInl),
                secondInliers = max(0, secondInl),
                elapsedMs = SystemClock.elapsedRealtime() - start,
                cropW = bgr.cols(),
                cropH = bgr.rows()
            )
        } finally {
            gray.release(); kp.release(); desc.release()
        }
    }

    private fun matchInliers(
        liveDesc: Mat,
        livePts: Array<Point>,
        ref: RefEntry,
        matcherLocal: BFMatcher,
        knnOut: ArrayList<MatOfDMatch>
    ): Int {
        try {
            knnOut.clear()
            matcherLocal.knnMatch(liveDesc, ref.descriptors, knnOut, 2)
            val srcList = ArrayList<Point>(knnOut.size)
            val dstList = ArrayList<Point>(knnOut.size)
            for (m in knnOut) {
                val arr = m.toArray()
                if (arr.size < 2) continue
                val m0 = arr[0]; val m1 = arr[1]
                if (m0.distance < RATIO_TEST * m1.distance) {
                    if (m0.queryIdx in livePts.indices && m0.trainIdx in ref.pts.indices) {
                        srcList.add(livePts[m0.queryIdx])
                        dstList.add(ref.pts[m0.trainIdx])
                    }
                }
            }
            if (srcList.size < MIN_GOOD_MATCHES) return 0
            val src = MatOfPoint2f(*srcList.toTypedArray())
            val dst = MatOfPoint2f(*dstList.toTypedArray())
            val inlierMask = Mat()
            val homography = try {
                Calib3d.findHomography(src, dst, Calib3d.RANSAC, RANSAC_REPROJ, inlierMask)
            } finally {
                src.release(); dst.release()
            }
            try {
                if (homography == null || homography.empty()) return 0
                if (inlierMask.empty()) return 0
                val bytes = ByteArray(inlierMask.rows() * inlierMask.cols())
                inlierMask.get(0, 0, bytes)
                var cnt = 0
                for (b in bytes) if (b.toInt() != 0) cnt++
                return if (cnt >= MIN_INLIERS) cnt else 0
            } finally {
                try { homography?.release() } catch (_: Throwable) {}
                inlierMask.release()
            }
        } catch (_: Throwable) {
            return 0
        }
    }

    /** Хроматическая гистограмма (r/(r+g+b), g/(r+g+b)) 16x16, усреднённая до 96 px по ширине. */
    private fun computeColorHistogram(bgr: Mat, mask: Mat?): FloatArray {
        val hist = FloatArray(HIST_SIZE * HIST_SIZE)
        if (bgr.empty()) return hist
        val small = Mat()
        val smallMask = Mat()
        try {
            val targetW = 96
            val h = bgr.rows(); val w = bgr.cols()
            if (w <= 0 || h <= 0) return hist
            val nh = max(8, (h * targetW.toDouble() / w).roundToInt())
            Imgproc.resize(bgr, small, Size(targetW.toDouble(), nh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            val useMask = mask != null && !mask.empty()
            if (useMask) {
                Imgproc.resize(mask, smallMask, Size(targetW.toDouble(), nh.toDouble()), 0.0, 0.0, Imgproc.INTER_NEAREST)
            }
            val bytes = ByteArray(small.rows() * small.cols() * 3)
            small.get(0, 0, bytes)
            val maskBytes: ByteArray? = if (useMask) {
                val mb = ByteArray(smallMask.rows() * smallMask.cols())
                smallMask.get(0, 0, mb)
                mb
            } else null
            var total = 0f
            var i = 0
            var idx = 0
            while (i + 2 < bytes.size) {
                if (maskBytes == null || maskBytes[idx].toInt() != 0) {
                    val b = bytes[i].toInt() and 0xFF
                    val g = bytes[i + 1].toInt() and 0xFF
                    val r = bytes[i + 2].toInt() and 0xFF
                    val sum = r + g + b
                    if (sum in 75..735) {
                        val rn = (r.toFloat() / sum) * (HIST_SIZE - 1)
                        val gn = (g.toFloat() / sum) * (HIST_SIZE - 1)
                        val bi = rn.roundToInt().coerceIn(0, HIST_SIZE - 1) * HIST_SIZE +
                            gn.roundToInt().coerceIn(0, HIST_SIZE - 1)
                        hist[bi] += 1f
                        total += 1f
                    }
                }
                i += 3
                idx++
            }
            if (total > 0f) for (k in hist.indices) hist[k] /= total
        } finally {
            small.release(); smallMask.release()
        }
        return hist
    }

    private fun histIntersection(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var s = 0f
        for (i in a.indices) s += min(a[i], b[i])
        return s.coerceIn(0f, 1f)
    }

    private fun orderCorners(corners: List<PtF>): List<PtF> {
        val cx = corners.sumOf { it.x.toDouble() } / corners.size
        val cy = corners.sumOf { it.y.toDouble() } / corners.size
        val sorted = corners.sortedBy { atan2(it.y.toDouble() - cy, it.x.toDouble() - cx) }
        val tlIndex = sorted.indices.minByOrNull { sorted[it].x + sorted[it].y } ?: 0
        return List(sorted.size) { sorted[(tlIndex + it) % sorted.size] }
    }

    private fun dist(a: PtF, b: PtF): Float {
        val dx = a.x - b.x; val dy = a.y - b.y
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    fun close() {
        for (r in refs) {
            try { r.descriptors.release() } catch (_: Throwable) {}
        }
        refs.clear()
        ready = false
    }
}
