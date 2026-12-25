package com.qin.rubscanner

import android.os.SystemClock
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ShapeStatus {
    /** Видны все 4 стороны / 4 угла купюры. */
    FULL,
    /** Видны 2 угла и 3 стороны (купюра частично уходит за границу кадра). */
    PARTIAL,
    /** Виден один угол и две стороны — купюра слишком близко / в упор. */
    ONE_CORNER,
    /** Прямоугольного контура купюры не найдено. */
    NONE,
    /** OpenCV не инициализировался — проверка формы недоступна. */
    UNAVAILABLE
}

data class PtF(val x: Float, val y: Float)

data class ShapeResult(
    val status: ShapeStatus,
    /** FULL: 4 угла по кругу (в координатах ориентированного кадра). PARTIAL: видимый полигон купюры. */
    val corners: List<PtF> = emptyList(),
    val aspect: Float = 0f,
    val areaRatio: Float = 0f,
    val frameW: Int = 0,
    val frameH: Int = 0,
    val elapsedMs: Long = 0L
) {
    val valid: Boolean get() = status == ShapeStatus.FULL || status == ShapeStatus.PARTIAL
}

/**
 * Геометрический детектор формы купюры на уменьшенной копии кадра.
 * Ищет прямоугольный контур (полный или частичный: 2 угла + 3 стороны) по прямым линиям,
 * а также один угол (две стороны) для подсказки «Отведите купюру дальше».
 */
class ShapeDetector {

    companion object {
        private const val WORK_LONG_SIDE = 256.0
        private const val PARALLEL_TOL_DEG = 20f
        private const val PERP_TOL_DEG = 25f
        private const val MIN_CORNER_ANGLE = 55f
        private const val MAX_CORNER_ANGLE = 125f
        private const val MIN_ASPECT = 0.75f
        private const val MAX_ASPECT = 3.6f
        private const val MIN_SIDE_COVERAGE = 0.50f
        private const val MIN_AREA_RATIO = 0.03f
        private const val MAX_AREA_RATIO = 0.92f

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

    val isAvailable: Boolean get() = openCvReady

    private data class Seg(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
        val dx: Float get() = x2 - x1
        val dy: Float get() = y2 - y1
        val len: Float get() = hypot(dx, dy)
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
        if (!openCvReady) return ShapeResult(ShapeStatus.UNAVAILABLE, elapsedMs = 0L)

        var rgba: Mat? = null
        var edges: Mat? = null
        var houghEdges: Mat? = null
        var linesMat: Mat? = null
        var kernel: Mat? = null
        try {
            rgba = FrameMats.orientedRgba(buffer, width, height, rowStride, pixelStride, rotationDegrees) ?: return ShapeResult(ShapeStatus.NONE)
            val ow = rgba.cols()
            val oh = rgba.rows()
            if (ow < 32 || oh < 32) return ShapeResult(ShapeStatus.NONE, frameW = ow, frameH = oh)

            val scale = WORK_LONG_SIDE / max(ow, oh).toDouble()
            val gw = max(1, (ow * scale).roundToInt())
            val gh = max(1, (oh * scale).roundToInt())

            // Края считаем по каждому цветовому каналу: граница купюры может быть слабой по яркости,
            // но заметной по цвету (например, купюра на фоне руки).
            edges = buildEdges(rgba, gw, gh)
            val edgeBytes = ByteArray(gw * gh)
            edges.get(0, 0, edgeBytes)

            val frameArea = gw.toFloat() * gh.toFloat()
            val minDim = min(gw, gh).toFloat()

            // 1. Сегменты Хафа и склейка коллинеарных кусков.
            houghEdges = Mat()
            kernel = Mat.ones(3, 3, CvType.CV_8UC1)
            Imgproc.dilate(edges, houghEdges, kernel, Point(-1.0, -1.0), 1)
            val segments = ArrayList<Seg>()
            val houghLines = Mat()
            linesMat = houghLines
            Imgproc.HoughLinesP(
                houghEdges, houghLines, 1.0, PI / 180.0,
                22, max(18.0, 0.10 * minDim.toDouble()), 10.0
            )
            val minSegLen = max(16f, 0.10f * minDim)
            for (i in 0 until houghLines.rows()) {
                val v = houghLines.get(i, 0) ?: continue
                if (v.size < 4) continue
                val s = Seg(v[0].toFloat(), v[1].toFloat(), v[2].toFloat(), v[3].toFloat())
                if (s.len >= minSegLen) segments.add(s)
            }
            val lines = mergeSegments(segments)
                .filter { it.len >= minSegLen }
                .sortedByDescending { it.len }
                .take(16)

            // 2. Полный четырёхугольник по прямым.
            var bestFull: FullCandidate? = null
            val parallelPairs = ArrayList<IntArray>()
            for (i in lines.indices) {
                for (j in i + 1 until lines.size) {
                    if (dirAngleDiff(lines[i], lines[j]) <= PARALLEL_TOL_DEG) {
                        parallelPairs.add(intArrayOf(i, j))
                    }
                }
            }
            for (pa in parallelPairs) {
                for (pb in parallelPairs) {
                    val a = lines[pa[0]]; val b = lines[pa[1]]
                    val c = lines[pb[0]]; val d = lines[pb[1]]
                    if (pa[0] == pb[0] || pa[0] == pb[1] || pa[1] == pb[0] || pa[1] == pb[1]) continue
                    val famAngle = abs(dirAngleDiff(a, c) - 90f)
                    if (famAngle > PERP_TOL_DEG) continue
                    val candidate = evaluateFullQuad(a, b, c, d, gw, gh, frameArea, minDim) ?: continue
                    if (bestFull == null || candidate.score > bestFull.score) bestFull = candidate
                }
            }

            // 2b. Полная купюра по двум длинным параллельным сторонам с проверкой коротких сторон
            // (короткие стороны могут быть перекрыты пальцами или плохо ловиться Хафом).
            for (pa in parallelPairs) {
                val candidate = evaluateFullByTwoSides(
                    lines[pa[0]], lines[pa[1]], gw, gh, frameArea, minDim, edgeBytes
                ) ?: continue
                if (bestFull == null || candidate.score > bestFull.score) bestFull = candidate
            }

            // 3. Полный контур как запасной вариант (свёрнутая/помятая купюра).
            val contourQuad = findFullByContour(edges, gw, gh, frameArea, minDim)
            if (contourQuad != null && (bestFull == null || contourQuad.score > bestFull.score)) {
                bestFull = contourQuad
            }
            if (bestFull != null) {
                val corners = bestFull.corners.map { PtF(it.x * ow / gw, it.y * oh / gh) }
                return ShapeResult(
                    status = ShapeStatus.FULL,
                    corners = corners,
                    aspect = bestFull.aspect,
                    areaRatio = bestFull.areaRatio,
                    frameW = ow,
                    frameH = oh,
                    elapsedMs = SystemClock.elapsedRealtime() - start
                )
            }

            // 4. Частичная купюра: 2 угла + 3 стороны (две параллельные стороны уходят за кадр).
            var bestPartial: PartialCandidate? = null
            for (pa in parallelPairs) {
                val a = lines[pa[0]]; val b = lines[pa[1]]
                for (ci in lines.indices) {
                    if (ci == pa[0] || ci == pa[1]) continue
                    val c = lines[ci]
                    if (abs(dirAngleDiff(a, c) - 90f) > PERP_TOL_DEG) continue
                    val candidate = evaluatePartial(a, b, c, gw, gh, frameArea, minDim) ?: continue
                    if (bestPartial == null || candidate.score > bestPartial.score) bestPartial = candidate
                }
            }
            if (bestPartial != null) {
                val poly = bestPartial.polygon.map { PtF(it.x * ow / gw, it.y * oh / gh) }
                return ShapeResult(
                    status = ShapeStatus.PARTIAL,
                    corners = poly,
                    aspect = bestPartial.aspect,
                    areaRatio = bestPartial.areaRatio,
                    frameW = ow,
                    frameH = oh,
                    elapsedMs = SystemClock.elapsedRealtime() - start
                )
            }

            // 5. Один угол + две стороны: купюра слишком близко.
            var oneCorner: OneCornerCandidate? = null
            for (i in lines.indices) {
                for (j in i + 1 until lines.size) {
                    val candidate = evaluateOneCorner(lines[i], lines[j], gw, gh, minDim) ?: continue
                    if (oneCorner == null || candidate.score > oneCorner.score) oneCorner = candidate
                }
            }
            if (oneCorner != null) {
                val corners = oneCorner.corners.map { PtF(it.x * ow / gw, it.y * oh / gh) }
                return ShapeResult(
                    status = ShapeStatus.ONE_CORNER,
                    corners = corners,
                    frameW = ow,
                    frameH = oh,
                    elapsedMs = SystemClock.elapsedRealtime() - start
                )
            }

            return ShapeResult(ShapeStatus.NONE, frameW = ow, frameH = oh, elapsedMs = SystemClock.elapsedRealtime() - start)
        } catch (_: Throwable) {
            return ShapeResult(ShapeStatus.NONE, elapsedMs = SystemClock.elapsedRealtime() - start)
        } finally {
            safeRelease(linesMat)
            safeRelease(houghEdges)
            safeRelease(kernel)
            safeRelease(edges)
            safeRelease(rgba)
        }
    }

    private fun safeRelease(m: Mat?) {
        try { m?.release() } catch (_: Throwable) {}
    }

    /** Canny по R/G/B объединённых через OR: граница купюры может отличаться только цветом. */
    private fun buildEdges(rgba: Mat, gw: Int, gh: Int): Mat {
        val small = Mat()
        val channel = Mat()
        val blur = Mat()
        val ce = Mat()
        val edges = Mat()
        try {
            Imgproc.resize(rgba, small, Size(gw.toDouble(), gh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            for (c in 0..2) {
                Core.extractChannel(small, channel, c)
                Imgproc.GaussianBlur(channel, blur, Size(3.0, 3.0), 0.0)
                Imgproc.Canny(blur, ce, 40.0, 110.0)
                if (c == 0) ce.copyTo(edges) else Core.bitwise_or(edges, ce, edges)
            }
        } finally {
            safeRelease(small); safeRelease(channel); safeRelease(blur); safeRelease(ce)
        }
        return edges
    }

    private data class FullCandidate(
        val corners: List<PtF>,
        val aspect: Float,
        val areaRatio: Float,
        val score: Float
    )

    private data class PartialCandidate(
        val polygon: List<PtF>,
        val aspect: Float,
        val areaRatio: Float,
        val score: Float
    )

    private data class OneCornerCandidate(val score: Float, val corners: List<PtF>)

    private fun evaluateFullQuad(
        a: Seg, b: Seg, c: Seg, d: Seg,
        gw: Int, gh: Int, frameArea: Float, minDim: Float
    ): FullCandidate? {
        val ac = intersect(a, c) ?: return null
        val ad = intersect(a, d) ?: return null
        val bd = intersect(b, d) ?: return null
        val bc = intersect(b, c) ?: return null
        val corners = listOf(ac, ad, bd, bc)
        if (!allInside(corners, gw, gh, margin = -0.5f)) return null
        if (!isConvex(corners)) return null

        val sideA = dist(ac, ad); val sideB = dist(bc, bd)
        val sideC = dist(ac, bc); val sideD = dist(ad, bd)
        val minSide = min(min(sideA, sideB), min(sideC, sideD))
        if (minSide < max(12f, 0.09f * minDim)) return null

        val avg1 = (sideA + sideB) * 0.5f
        val avg2 = (sideC + sideD) * 0.5f
        val aspect = max(avg1, avg2) / max(1e-3f, min(avg1, avg2))
        if (aspect < MIN_ASPECT || aspect > MAX_ASPECT) return null

        val angles = listOf(
            angleAt(ad, ac, bd), angleAt(ac, ad, bc),
            angleAt(bc, bd, ac), angleAt(bd, bc, ad)
        )
        if (angles.any { it < MIN_CORNER_ANGLE || it > MAX_CORNER_ANGLE }) return null

        val covA = coverage(a, ac, ad)
        val covB = coverage(b, bc, bd)
        val covC = coverage(c, ac, bc)
        val covD = coverage(d, ad, bd)
        if (min(min(covA, covB), min(covC, covD)) < MIN_SIDE_COVERAGE) return null
        if (!segmentReaches(a, ac, ad) || !segmentReaches(b, bc, bd) ||
            !segmentReaches(c, ac, bc) || !segmentReaches(d, ad, bd)
        ) return null

        val areaRatio = polygonArea(corners) / frameArea
        if (areaRatio < MIN_AREA_RATIO || areaRatio > MAX_AREA_RATIO) return null

        val covSum = (covA + covB + covC + covD) * 0.25f
        val score = areaRatio * covSum
        return FullCandidate(corners, aspect, areaRatio, score)
    }

    private fun evaluateFullByTwoSides(
        a: Seg, b: Seg, gw: Int, gh: Int, frameArea: Float, minDim: Float, edgeBytes: ByteArray
    ): FullCandidate? {
        val la = a.len; val lb = b.len
        if (la < 1e-3f || lb < 1e-3f) return null
        if (min(la, lb) < max(18f, 0.22f * minDim) || max(la, lb) / min(la, lb) > 1.7f) return null
        val nx = -a.dy / la; val ny = a.dx / la
        val h1 = abs((b.x1 - a.x1) * nx + (b.y1 - a.y1) * ny)
        val h2 = abs((b.x2 - a.x1) * nx + (b.y2 - a.y1) * ny)
        val hAvg = (h1 + h2) * 0.5f
        if (hAvg < max(18f, 0.10f * minDim)) return null

        val ux = a.dx / la; val uy = a.dy / la
        val t1 = (b.x1 - a.x1) * ux + (b.y1 - a.y1) * uy
        val t2 = (b.x2 - a.x1) * ux + (b.y2 - a.y1) * uy
        val bMin = min(t1, t2); val bMax = max(t1, t2)
        val tol = 0.25f * max(la, lb) + 6f
        if (abs(bMin) > tol || abs(bMax - la) > tol) return null

        val qLeft = if (t1 <= t2) PtF(b.x1, b.y1) else PtF(b.x2, b.y2)
        val qRight = if (t1 <= t2) PtF(b.x2, b.y2) else PtF(b.x1, b.y1)
        val p1 = PtF(a.x1, a.y1); val p2 = PtF(a.x2, a.y2)
        val corners = listOf(p1, p2, qRight, qLeft)
        if (!allInside(corners, gw, gh, margin = -0.5f)) return null
        if (!isConvex(corners)) return null

        val angles = listOf(
            angleAt(p2, p1, qRight),
            angleAt(qRight, p2, qLeft),
            angleAt(qLeft, qRight, p1),
            angleAt(p1, qLeft, p2)
        )
        if (angles.any { it < MIN_CORNER_ANGLE || it > MAX_CORNER_ANGLE }) return null

        // Короткие стороны не обязаны быть найдены Хафом, но край купюры вдоль них должен быть виден.
        if (edgeSupport(edgeBytes, gw, gh, p1, qLeft) < 0.40f) return null
        if (edgeSupport(edgeBytes, gw, gh, p2, qRight) < 0.40f) return null

        val spanLong = max(la, bMax - bMin)
        val aspect = max(spanLong, hAvg) / max(1e-3f, min(spanLong, hAvg))
        if (aspect < MIN_ASPECT || aspect > MAX_ASPECT) return null
        val areaRatio = polygonArea(corners) / frameArea
        if (areaRatio < MIN_AREA_RATIO || areaRatio > MAX_AREA_RATIO) return null
        return FullCandidate(corners, aspect, areaRatio, areaRatio * 0.8f)
    }

    /** Доля точек отрезка, рядом с которыми (в радиусе 1 px) есть пиксель края. */
    private fun edgeSupport(edgeBytes: ByteArray, gw: Int, gh: Int, p: PtF, q: PtF): Float {
        val len = dist(p, q)
        if (len < 2f) return 0f
        val steps = max(2, len.roundToInt())
        var hits = 0
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = (p.x + (q.x - p.x) * t).roundToInt()
            val y = (p.y + (q.y - p.y) * t).roundToInt()
            var found = false
            for (dy in -1..1) {
                val yy = y + dy
                if (yy < 0 || yy >= gh) continue
                val base = yy * gw
                for (dx in -1..1) {
                    val xx = x + dx
                    if (xx < 0 || xx >= gw) continue
                    if (edgeBytes[base + xx].toInt() != 0) { found = true; break }
                }
                if (found) break
            }
            if (found) hits++
        }
        return hits.toFloat() / (steps + 1)
    }

    private fun evaluatePartial(
        a: Seg, b: Seg, c: Seg,
        gw: Int, gh: Int, frameArea: Float, minDim: Float
    ): PartialCandidate? {
        val q1 = intersect(a, c) ?: return null
        val q2 = intersect(b, c) ?: return null
        if (!pointInside(q1, gw, gh, 0.5f) || !pointInside(q2, gw, gh, 0.5f)) return null
        val shortLen = dist(q1, q2)
        if (shortLen < max(10f, 0.075f * minDim)) return null
        val covC = coverage(c, q1, q2)
        if (covC < MIN_SIDE_COVERAGE || !segmentReaches(c, q1, q2)) return null

        // Куда смотрят длинные стороны от короткой: в сторону от кадра, а не наоборот.
        val farA = fartherEndpoint(a, q1) ?: return null
        val farB = fartherEndpoint(b, q2) ?: return null
        val extA = dist(q1, farA)
        val extB = dist(q2, farB)
        val minExt = max(14f, 0.18f * minDim)
        if (extA < minExt || extB < minExt) return null
        val borderTol = max(8f, 0.07f * minDim)
        if (distToBorder(farA, gw, gh) > borderTol || distToBorder(farB, gw, gh) > borderTol) return null

        val vcx = q2.x - q1.x
        val vcy = q2.y - q1.y
        val sideA = cross(vcx, vcy, farA.x - q1.x, farA.y - q1.y)
        val sideB = cross(vcx, vcy, farB.x - q1.x, farB.y - q1.y)
        if (abs(sideA) < 4f || abs(sideB) < 4f) return null
        if ((sideA > 0) != (sideB > 0)) return null

        // Видимая часть купюры = кадр, обрезанный тремя полуплоскостями.
        val testA = PtF((q2.x + farB.x) * 0.5f, (q2.y + farB.y) * 0.5f)
        val testB = PtF((q1.x + farA.x) * 0.5f, (q1.y + farA.y) * 0.5f)
        val testC = PtF(
            (q1.x + farA.x + q2.x + farB.x) * 0.25f,
            (q1.y + farA.y + q2.y + farB.y) * 0.25f
        )
        var poly = listOf(
            PtF(0f, 0f), PtF(gw.toFloat(), 0f),
            PtF(gw.toFloat(), gh.toFloat()), PtF(0f, gh.toFloat())
        )
        poly = clipHalfPlane(poly, a, testA) ?: return null
        poly = clipHalfPlane(poly, b, testB) ?: return null
        poly = clipHalfPlane(poly, c, testC) ?: return null
        if (poly.size < 3) return null

        val areaRatio = polygonArea(poly) / frameArea
        if (areaRatio < MIN_AREA_RATIO || areaRatio > MAX_AREA_RATIO) return null

        // Для PARTIAL соотношение сторон приблизительное — используем только для инфо.
        val aspect = (max(extA, extB) * 2f + shortLen) / max(1e-3f, shortLen)
        val score = areaRatio * covC * ((extA + extB) / (2f * minDim))
        return PartialCandidate(poly, aspect, areaRatio, score)
    }

    private fun evaluateOneCorner(a: Seg, b: Seg, gw: Int, gh: Int, minDim: Float): OneCornerCandidate? {
        val angle = dirAngleDiff(a, b)
        if (angle < MIN_CORNER_ANGLE || angle > MAX_CORNER_ANGLE) return null
        val q = intersect(a, b) ?: return null
        if (!pointInside(q, gw, gh, 1f)) return null

        val farA = fartherEndpoint(a, q) ?: return null
        val farB = fartherEndpoint(b, q) ?: return null
        val lenA = dist(q, farA)
        val lenB = dist(q, farB)
        val minLen = max(18f, 0.18f * minDim)
        if (lenA < minLen || lenB < minLen) return null
        val borderTol = max(9f, 0.08f * minDim)
        if (distToBorder(farA, gw, gh) > borderTol || distToBorder(farB, gw, gh) > borderTol) return null

        val rayAngle = angleBetween(
            farA.x - q.x, farA.y - q.y,
            farB.x - q.x, farB.y - q.y
        )
        if (rayAngle < MIN_CORNER_ANGLE || rayAngle > MAX_CORNER_ANGLE) return null

        // Угол должен быть у конца сегмента, а не в его середине.
        val nearA = min(dist(q, endpoint1(a)), dist(q, endpoint2(a)))
        val nearB = min(dist(q, endpoint1(b)), dist(q, endpoint2(b)))
        if (nearA > max(12f, 0.5f * lenA + 6f) || nearB > max(12f, 0.5f * lenB + 6f)) return null

        return OneCornerCandidate(
            score = (lenA + lenB) * (1f - abs(rayAngle - 90f) / 90f),
            corners = listOf(q, farA, farB)
        )
    }

    private fun findFullByContour(
        edges: Mat, gw: Int, gh: Int, frameArea: Float, minDim: Float
    ): FullCandidate? {
        val dilated = Mat()
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            Imgproc.dilate(edges, dilated, Mat(), Point(-1.0, -1.0), 2)
            Imgproc.findContours(dilated, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            var best: FullCandidate? = null
            for (contour in contours) {
                val contourArea = Imgproc.contourArea(contour)
                if (contourArea < MIN_AREA_RATIO * frameArea || contourArea > MAX_AREA_RATIO * frameArea) continue
                val pts = contour.toArray()
                if (pts.size < 4) continue
                val c2f = MatOfPoint2f(*pts)
                val approx = MatOfPoint2f()
                try {
                    val perimeter = Imgproc.arcLength(c2f, true)
                    Imgproc.approxPolyDP(c2f, approx, 0.025 * perimeter, true)
                    val ap = approx.toArray()
                    if (ap.size != 4) continue
                    val corners = ap.map { PtF(it.x.toFloat(), it.y.toFloat()) }
                    if (!allInside(corners, gw, gh, margin = 2f)) continue
                    if (!isConvex(corners)) continue
                    val side1 = dist(corners[0], corners[1]); val side2 = dist(corners[1], corners[2])
                    val side3 = dist(corners[2], corners[3]); val side4 = dist(corners[3], corners[0])
                    if (min(min(side1, side3), min(side2, side4)) < max(12f, 0.09f * minDim)) continue
                    val avg1 = (side1 + side3) * 0.5f
                    val avg2 = (side2 + side4) * 0.5f
                    val aspect = max(avg1, avg2) / max(1e-3f, min(avg1, avg2))
                    if (aspect < MIN_ASPECT || aspect > MAX_ASPECT) continue
                    val angles = listOf(
                        angleAt(corners[1], corners[0], corners[2]),
                        angleAt(corners[2], corners[1], corners[3]),
                        angleAt(corners[3], corners[2], corners[0]),
                        angleAt(corners[0], corners[3], corners[1])
                    )
                    if (angles.any { it < MIN_CORNER_ANGLE || it > MAX_CORNER_ANGLE }) continue
                    val quadArea = polygonArea(corners)
                    val areaRatio = quadArea / frameArea
                    if (areaRatio < MIN_AREA_RATIO || areaRatio > MAX_AREA_RATIO) continue
                    val fill = (contourArea / max(1.0, quadArea.toDouble())).toFloat()
                    if (fill < 0.70f) continue
                    val score = areaRatio * fill * 0.9f
                    if (best == null || score > best.score) best = FullCandidate(corners, aspect, areaRatio, score)
                } finally {
                    c2f.release(); approx.release()
                }
            }
            return best
        } finally {
            for (c in contours) { try { c.release() } catch (_: Throwable) {} }
            try { hierarchy.release() } catch (_: Throwable) {}
            try { dilated.release() } catch (_: Throwable) {}
        }
    }

    // ---------------- Геометрия ----------------

    private fun dist(a: PtF, b: PtF): Float = hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble()).toFloat()

    private fun endpoint1(s: Seg) = PtF(s.x1, s.y1)
    private fun endpoint2(s: Seg) = PtF(s.x2, s.y2)

    private fun cross(ax: Float, ay: Float, bx: Float, by: Float): Float = ax * by - ay * bx

    private fun intersect(a: Seg, b: Seg): PtF? {
        val det = a.dx * b.dy - a.dy * b.dx
        if (abs(det) < 1e-4f) return null
        val t = ((b.x1 - a.x1) * b.dy - (b.y1 - a.y1) * b.dx) / det
        return PtF(a.x1 + a.dx * t, a.y1 + a.dy * t)
    }

    /** Угол между направлениями прямых (без учёта знака), 0..90°. */
    private fun dirAngleDiff(a: Seg, b: Seg): Float {
        val la = a.len; val lb = b.len
        if (la < 1e-3f || lb < 1e-3f) return 0f
        val dot = ((a.dx * b.dx + a.dy * b.dy) / (la * lb)).coerceIn(-1f, 1f)
        val ang = Math.toDegrees(acos(dot.toDouble())).toFloat()
        return if (ang > 90f) 180f - ang else ang
    }

    private fun angleAt(corner: PtF, p1: PtF, p2: PtF): Float {
        val ax = p1.x - corner.x; val ay = p1.y - corner.y
        val bx = p2.x - corner.x; val by = p2.y - corner.y
        val la = hypot(ax.toDouble(), ay.toDouble()).toFloat()
        val lb = hypot(bx.toDouble(), by.toDouble()).toFloat()
        if (la < 1e-3f || lb < 1e-3f) return 0f
        return Math.toDegrees(acos(((ax * bx + ay * by) / (la * lb)).coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    private fun angleBetween(ax: Float, ay: Float, bx: Float, by: Float): Float {
        val la = hypot(ax.toDouble(), ay.toDouble()).toFloat()
        val lb = hypot(bx.toDouble(), by.toDouble()).toFloat()
        if (la < 1e-3f || lb < 1e-3f) return 0f
        return Math.toDegrees(acos(((ax * bx + ay * by) / (la * lb)).coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    private fun isConvex(poly: List<PtF>): Boolean {
        if (poly.size < 3) return false
        var sign = 0f
        for (i in poly.indices) {
            val p = poly[i]
            val q = poly[(i + 1) % poly.size]
            val r = poly[(i + 2) % poly.size]
            val cr = cross(q.x - p.x, q.y - p.y, r.x - q.x, r.y - q.y)
            if (abs(cr) < 1e-3f) continue
            if (sign == 0f) sign = cr else if ((cr > 0) != (sign > 0)) return false
        }
        return sign != 0f
    }

    private fun polygonArea(poly: List<PtF>): Float {
        if (poly.size < 3) return 0f
        var s = 0f
        for (i in poly.indices) {
            val p = poly[i]; val q = poly[(i + 1) % poly.size]
            s += p.x * q.y - q.x * p.y
        }
        return abs(s) * 0.5f
    }

    private fun pointInside(p: PtF, gw: Int, gh: Int, margin: Float): Boolean {
        return p.x >= margin && p.y >= margin && p.x <= gw - margin && p.y <= gh - margin
    }

    private fun allInside(points: List<PtF>, gw: Int, gh: Int, margin: Float): Boolean {
        return points.all { pointInside(it, gw, gh, margin) }
    }

    private fun distToBorder(p: PtF, gw: Int, gh: Int): Float {
        return min(min(p.x, gw - p.x), min(p.y, gh - p.y))
    }

    private fun coverage(seg: Seg, p: PtF, q: PtF): Float {
        val len = dist(p, q)
        if (len < 1e-3f) return 0f
        val ux = (q.x - p.x) / len; val uy = (q.y - p.y) / len
        val t1 = (seg.x1 - p.x) * ux + (seg.y1 - p.y) * uy
        val t2 = (seg.x2 - p.x) * ux + (seg.y2 - p.y) * uy
        val sMin = min(t1, t2); val sMax = max(t1, t2)
        val overlap = max(0f, min(len, sMax) - max(0f, sMin))
        return overlap / len
    }

    private fun segmentReaches(seg: Seg, p: PtF, q: PtF): Boolean {
        val len = dist(p, q)
        if (len < 1e-3f) return false
        val ux = (q.x - p.x) / len; val uy = (q.y - p.y) / len
        val t1 = (seg.x1 - p.x) * ux + (seg.y1 - p.y) * uy
        val t2 = (seg.x2 - p.x) * ux + (seg.y2 - p.y) * uy
        val tol = 0.18f * len + 6f
        return min(t1, t2) <= tol && max(t1, t2) >= len - tol
    }

    private fun fartherEndpoint(seg: Seg, from: PtF): PtF? {
        val d1 = dist(from, endpoint1(seg))
        val d2 = dist(from, endpoint2(seg))
        if (max(d1, d2) < 1e-3f) return null
        return if (d1 >= d2) endpoint1(seg) else endpoint2(seg)
    }

    private fun clipHalfPlane(poly: List<PtF>, line: Seg, keepPoint: PtF): List<PtF>? {
        if (poly.isEmpty()) return null
        val ax = line.x1; val ay = line.y1
        val dx = line.dx; val dy = line.dy
        if (hypot(dx.toDouble(), dy.toDouble()) < 1e-3) return null
        val testSign = cross(dx, dy, keepPoint.x - ax, keepPoint.y - ay)
        if (abs(testSign) < 1e-3f) return null
        val keepPositive = testSign > 0f
        fun inside(p: PtF): Boolean {
            val cr = cross(dx, dy, p.x - ax, p.y - ay)
            return if (keepPositive) cr >= -1e-3f else cr <= 1e-3f
        }
        val out = ArrayList<PtF>(poly.size + 1)
        for (i in poly.indices) {
            val cur = poly[i]
            val prev = poly[(i - 1 + poly.size) % poly.size]
            val curIn = inside(cur)
            val prevIn = inside(prev)
            if (curIn) {
                if (!prevIn) {
                    val ip = segmentLineIntersection(prev, cur, ax, ay, dx, dy)
                    if (ip != null) out.add(ip)
                }
                out.add(cur)
            } else if (prevIn) {
                val ip = segmentLineIntersection(prev, cur, ax, ay, dx, dy)
                if (ip != null) out.add(ip)
            }
        }
        return if (out.size >= 3) out else null
    }

    private fun segmentLineIntersection(p: PtF, q: PtF, ax: Float, ay: Float, dx: Float, dy: Float): PtF? {
        val sp = cross(dx, dy, p.x - ax, p.y - ay)
        val sq = cross(dx, dy, q.x - ax, q.y - ay)
        val denom = sp - sq
        if (abs(denom) < 1e-6f) return null
        val t = sp / denom
        return PtF(p.x + (q.x - p.x) * t, p.y + (q.y - p.y) * t)
    }

    private fun mergeSegments(input: List<Seg>): List<Seg> {
        val segs = input.sortedByDescending { it.len }.take(48).toMutableList()
        var mergedAny = true
        var guard = 0
        while (mergedAny && guard < 200) {
            guard++
            mergedAny = false
            outer@ for (i in 0 until segs.size) {
                for (j in i + 1 until segs.size) {
                    val m = tryMerge(segs[i], segs[j])
                    if (m != null) {
                        segs[i] = m
                        segs.removeAt(j)
                        mergedAny = true
                        break@outer
                    }
                }
            }
        }
        return segs
    }

    private fun tryMerge(a: Seg, b: Seg): Seg? {
        val la = a.len
        if (la < 1e-3f || b.len < 1e-3f) return null
        if (dirAngleDiff(a, b) > 2.5f) return null
        val nx = -a.dy / la; val ny = a.dx / la
        val d1 = abs((b.x1 - a.x1) * nx + (b.y1 - a.y1) * ny)
        val d2 = abs((b.x2 - a.x1) * nx + (b.y2 - a.y1) * ny)
        if (max(d1, d2) > 2.2f) return null
        val ux = a.dx / la; val uy = a.dy / la
        val t1 = (b.x1 - a.x1) * ux + (b.y1 - a.y1) * uy
        val t2 = (b.x2 - a.x1) * ux + (b.y2 - a.y1) * uy
        val bMin = min(t1, t2); val bMax = max(t1, t2)
        val gap = max(0f, max(bMin - la, -bMax))
        if (gap > 8f) return null

        val dot = a.dx * b.dx + a.dy * b.dy
        val bdx = if (dot >= 0f) b.dx else -b.dx
        val bdy = if (dot >= 0f) b.dy else -b.dy
        var mdx = a.dx + bdx; var mdy = a.dy + bdy
        val ml = hypot(mdx.toDouble(), mdy.toDouble()).toFloat()
        if (ml < 1e-3f) return null
        mdx /= ml; mdy /= ml
        val ox = (a.x1 + a.x2 + b.x1 + b.x2) * 0.25f
        val oy = (a.y1 + a.y2 + b.y1 + b.y2) * 0.25f
        val ts = floatArrayOf(
            (a.x1 - ox) * mdx + (a.y1 - oy) * mdy,
            (a.x2 - ox) * mdx + (a.y2 - oy) * mdy,
            (b.x1 - ox) * mdx + (b.y1 - oy) * mdy,
            (b.x2 - ox) * mdx + (b.y2 - oy) * mdy
        )
        val tMin = ts.minOrNull() ?: return null
        val tMax = ts.maxOrNull() ?: return null
        return Seg(
            ox + mdx * tMin, oy + mdy * tMin,
            ox + mdx * tMax, oy + mdy * tMax
        )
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
                Mat(height, width, CvType.CV_8UC4, dup)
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
