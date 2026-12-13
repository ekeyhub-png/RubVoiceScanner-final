package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class DetectedTextBox(
    val rect: RectF,
    val text: String,
    val isMatchedKeyword: Boolean
)

data class ClassificationResult(
    val label: String,
    val confidence: Float,
    val rawText: String = "",
    val banknoteRect: RectF? = null,
    val boxes: List<DetectedTextBox> = emptyList(),
    val imageWidth: Int = 1,
    val imageHeight: Int = 1
)

class MoneyClassifier(context: Context) {

    private var tessApi: TessBaseAPI? = null
    var initError: String? = null
        private set

    init {
        try {
            val dataDir = File(context.filesDir, "tesseract")
            val tessDataDir = File(dataDir, "tessdata")
            if (!tessDataDir.exists()) {
                tessDataDir.mkdirs()
            }

            val trainedFile = File(tessDataDir, "rus.traineddata")
            if (!trainedFile.exists() || trainedFile.length() == 0L) {
                context.assets.open("tessdata/rus.traineddata").use { input ->
                    FileOutputStream(trainedFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }

            val api = TessBaseAPI()
            val ok = api.init(dataDir.absolutePath, "rus")
            if (ok) {
                api.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
                api.setVariable(
                    TessBaseAPI.VAR_CHAR_WHITELIST,
                    "АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ0123456789 "
                )
                tessApi = api
            } else {
                initError = "Не удалось запустить Tesseract (rus)"
            }
        } catch (e: Throwable) {
            initError = "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun isReady(): Boolean = tessApi != null

    fun classify(bitmap: Bitmap): ClassificationResult? {
        val api = tessApi ?: return null

        return try {
            val workBitmap = downscaleBitmap(bitmap, 1024)
            val w = workBitmap.width
            val h = workBitmap.height

            // 1. Ищем до 2 самых контрастных областей купюры (синяя рамка)
            val candidateRegions = findHighContrastRegions(workBitmap, maxRegions = 2)
            val primaryTargetRect = candidateRegions.firstOrNull()?.let { RectF(it) }

            val allBoxes = mutableListOf<DetectedTextBox>()
            val allTokens = mutableListOf<String>()

            // Проверяем прямые углы (0, 90, 270, 180) и диагональные (-35, +35)
            val angles = floatArrayOf(0f, 90f, 270f, 180f, -35f, 35f)

            for (region in candidateRegions) {
                val rawCrop = Bitmap.createBitmap(
                    workBitmap,
                    region.left,
                    region.top,
                    region.width().coerceAtLeast(16),
                    region.height().coerceAtLeast(16)
                )

                // Готовим два варианта вырезанного куска:
                // 1) Чёткий контрастный (для обычного шрифта и цифр 100, 200, 1000, 2000, 5000)
                val crispCrop = enhanceContrastOnly(rawCrop)
                // 2) Сглаженный контрастный (для контурных/штрихованных цифр 10 и 500)
                val smoothCrop = smoothAndEnhanceContourFont(rawCrop)
                rawCrop.recycle()

                val variants = listOf(crispCrop, smoothCrop)

                for (variant in variants) {
                    for (angle in angles) {
                        val rotatedCrop = if (angle == 0f) {
                            variant
                        } else {
                            rotateBitmapKeepBounds(variant, angle)
                        }

                        readTextFromCrop(
                            api = api,
                            crop = rotatedCrop,
                            angle = angle,
                            origCropW = variant.width.toFloat(),
                            origCropH = variant.height.toFloat(),
                            offsetX = region.left.toFloat(),
                            offsetY = region.top.toFloat(),
                            outBoxes = allBoxes,
                            outTokens = allTokens
                        )

                        if (rotatedCrop !== variant) {
                            rotatedCrop.recycle()
                        }

                        val currentCombined = allTokens.distinct().joinToString(" ")
                        val earlyMatch = matchBanknoteFromCrop(currentCombined)
                        if (earlyMatch != null) {
                            crispCrop.recycle()
                            smoothCrop.recycle()
                            if (workBitmap !== bitmap) workBitmap.recycle()
                            return ClassificationResult(
                                label = earlyMatch,
                                confidence = 0.97f,
                                rawText = currentCombined,
                                banknoteRect = RectF(region),
                                boxes = allBoxes,
                                imageWidth = w,
                                imageHeight = h
                            )
                        }
                    }
                }

                crispCrop.recycle()
                smoothCrop.recycle()
            }

            if (workBitmap !== bitmap) workBitmap.recycle()

            val combinedText = allTokens.distinct().joinToString(" ")
            val finalLabel = matchBanknoteFromCrop(combinedText)

            if (finalLabel != null) {
                ClassificationResult(finalLabel, 0.96f, combinedText, primaryTargetRect, allBoxes, w, h)
            } else {
                ClassificationResult("background", 0.1f, combinedText, primaryTargetRect, allBoxes, w, h)
            }
        } catch (e: Throwable) {
            initError = "OCR error: ${e.message}"
            null
        }
    }

    private fun findHighContrastRegions(bmp: Bitmap, maxRegions: Int): List<Rect> {
        val w = bmp.width
        val h = bmp.height
        val gridCols = 8
        val gridRows = 6
        val cellW = w / gridCols
        val cellH = h / gridRows

        if (cellW < 20 || cellH < 20) {
            return listOf(Rect(0, 0, w, h))
        }

        data class ScoredCell(val col: Int, val row: Int, val score: Float)
        val cells = mutableListOf<ScoredCell>()

        for (r in 0 until gridRows) {
            for (c in 0 until gridCols) {
                val startX = c * cellW
                val startY = r * cellH
                val endX = min(w - 4, startX + cellW)
                val endY = min(h - 4, startY + cellH)

                var strongEdges = 0f
                var samples = 0

                for (y in startY until endY step 4) {
                    for (x in startX until endX step 4) {
                        val p = bmp.getPixel(x, y)
                        val pR = bmp.getPixel(x + 4, y)
                        val pD = bmp.getPixel(x, y + 4)

                        val l = (Color.red(p) * 3 + Color.green(p) * 6 + Color.blue(p)) / 10
                        val lR = (Color.red(pR) * 3 + Color.green(pR) * 6 + Color.blue(pR)) / 10
                        val lD = (Color.red(pD) * 3 + Color.green(pD) * 6 + Color.blue(pD)) / 10

                        val diff = abs(l - lR) + abs(l - lD)
                        if (diff > 35) {
                            strongEdges += diff
                        }
                        samples++
                    }
                }

                val centerWeight = if (c in 1..6 && r in 1..4) 1.25f else 0.9f
                val score = if (samples > 0) (strongEdges / samples) * centerWeight else 0f
                cells.add(ScoredCell(c, r, score))
            }
        }

        val sorted = cells.sortedByDescending { it.score }
        val regions = mutableListOf<Rect>()

        for (topCell in sorted) {
            if (regions.size >= maxRegions) break
            if (topCell.score < 5f) break

            val left = max(0, (topCell.col - 1) * cellW)
            val top = max(0, (topCell.row - 1) * cellH)
            val right = min(w, (topCell.col + 2) * cellW)
            val bottom = min(h, (topCell.row + 2) * cellH)
            val candidate = Rect(left, top, right, bottom)

            val overlaps = regions.any { existing ->
                val interLeft = max(existing.left, candidate.left)
                val interTop = max(existing.top, candidate.top)
                val interRight = min(existing.right, candidate.right)
                val interBottom = min(existing.bottom, candidate.bottom)
                if (interRight <= interLeft || interBottom <= interTop) {
                    false
                } else {
                    val interArea = (interRight - interLeft) * (interBottom - interTop)
                    val candArea = candidate.width() * candidate.height()
                    interArea > candArea * 0.50f
                }
            }

            if (!overlaps) {
                regions.add(candidate)
            }
        }

        return if (regions.isEmpty()) listOf(Rect(0, 0, w, h)) else regions
    }

    private fun enhanceContrastOnly(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint()

        val contrast = 1.45f
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val cm = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun smoothAndEnhanceContourFont(src: Bitmap): Bitmap {
        val halfW = (src.width * 0.65f).toInt().coerceAtLeast(12)
        val halfH = (src.height * 0.65f).toInt().coerceAtLeast(12)
        val down = Bitmap.createScaledBitmap(src, halfW, halfH, true)
        val smoothed = Bitmap.createScaledBitmap(down, src.width, src.height, true)
        if (down !== src) down.recycle()

        val result = enhanceContrastOnly(smoothed)
        smoothed.recycle()
        return result
    }

    private fun readTextFromCrop(
        api: TessBaseAPI,
        crop: Bitmap,
        angle: Float,
        origCropW: Float,
        origCropH: Float,
        offsetX: Float,
        offsetY: Float,
        outBoxes: MutableList<DetectedTextBox>,
        outTokens: MutableList<String>
    ) {
        api.setImage(crop)

        // Внутри синей рамки показываем и читаем все слова высотой от 15px (убираем только мелкий шум)
        val minBoxHeightPx = 15f

        val iterator = api.resultIterator ?: return
        iterator.begin()
        do {
            val word = iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                ?.uppercase()
                ?.replace('Ё', 'Е')
                ?.replace(Regex("[^А-Я0-9]"), "")
                ?.trim() ?: ""

            val rect = iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
            if (word.length >= 2 && rect != null && rect.height() >= minBoxHeightPx) {
                val unrotated = mapRectBackFromArbitraryAngle(
                    r = RectF(rect),
                    angleDeg = angle,
                    rotW = crop.width.toFloat(),
                    rotH = crop.height.toFloat(),
                    origW = origCropW,
                    origH = origCropH
                )
                val fullFrameRect = RectF(
                    unrotated.left + offsetX,
                    unrotated.top + offsetY,
                    unrotated.right + offsetX,
                    unrotated.bottom + offsetY
                )

                outTokens.add(word)
                outBoxes.add(
                    DetectedTextBox(
                        rect = fullFrameRect,
                        text = word,
                        isMatchedKeyword = isBanknoteToken(word)
                    )
                )
            }
        } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
        iterator.delete()
    }

    private fun rotateBitmapKeepBounds(src: Bitmap, angleDeg: Float): Bitmap {
        val matrix = Matrix().apply { postRotate(angleDeg) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun mapRectBackFromArbitraryAngle(
        r: RectF,
        angleDeg: Float,
        rotW: Float,
        rotH: Float,
        origW: Float,
        origH: Float
    ): RectF {
        if (angleDeg == 0f) return r
        val rad = Math.toRadians((-angleDeg).toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        val cxRot = rotW / 2f
        val cyRot = rotH / 2f
        val cxOrig = origW / 2f
        val cyOrig = origH / 2f

        val pts = floatArrayOf(
            r.left - cxRot, r.top - cyRot,
            r.right - cxRot, r.top - cyRot,
            r.right - cxRot, r.bottom - cyRot,
            r.left - cxRot, r.bottom - cyRot
        )

        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE

        for (i in 0 until 8 step 2) {
            val x = pts[i] * cosA - pts[i + 1] * sinA + cxOrig
            val y = pts[i] * sinA + pts[i + 1] * cosA + cyOrig
            minX = min(minX, x)
            minY = min(minY, y)
            maxX = max(maxX, x)
            maxY = max(maxY, y)
        }

        return RectF(
            minX.coerceIn(0f, origW),
            minY.coerceIn(0f, origH),
            maxX.coerceIn(0f, origW),
            maxY.coerceIn(0f, origH)
        )
    }

    private fun downscaleBitmap(src: Bitmap, maxSide: Int): Bitmap {
        val currentMax = max(src.width, src.height)
        if (currentMax <= maxSide) return src
        val scale = maxSide.toFloat() / currentMax.toFloat()
        val newW = (src.width * scale).toInt().coerceAtLeast(1)
        val newH = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    private fun isBanknoteToken(word: String): Boolean {
        val keywords = listOf(
            "БИЛЕТ", "БАНК", "РОССИ", "РУБЛ", "ТЫС", "ПЯТЬ", "ДВЕ", "ОДНА",
            "ПЯТЬСОТ", "ДВЕСТИ", "СТО", "ПЯТЬДЕСЯТ", "ДЕСЯТЬ",
            "5000", "2000", "1000", "500", "200", "100", "50", "10", "5"
        )
        return keywords.any { word.contains(it) }
    }

    private fun matchBanknoteFromCrop(text: String): String? {
        if (text.length < 2) return null

        val antiBanknoteWords = listOf(
            "ЦЕНА", "АКЦИЯ", "СКИДКА", "ИТОГО", "СУММА", "ЧЕК", "КАССА",
            "АРТИКУЛ", "МАССА", "СОСТАВ", "ГОДЕН", "ДАТА", "ТЕЛ", "ИНН"
        )
        if (antiBanknoteWords.any { text.contains(it) }) {
            return null
        }

        val lettersNormalized = text
            .replace('0', 'О')
            .replace('6', 'Б')
            .replace('3', 'З')
            .replace('4', 'Ч')

        val digitsNormalized = text
            .replace('О', '0')
            .replace('З', '3')

        val hasBankMarker =
            lettersNormalized.contains("БИЛЕТ") ||
            lettersNormalized.contains("БАНК") ||
            lettersNormalized.contains("РОССИ") ||
            lettersNormalized.contains("РУБЛ")

        val wordLabel = when {
            lettersNormalized.contains("ПЯТЬ ТЫС") || lettersNormalized.contains("ПЯТЬТЫС") -> "banknote_5000"
            lettersNormalized.contains("ДВЕ ТЫС") || lettersNormalized.contains("ДВЕТЫС") -> "banknote_2000"
            lettersNormalized.contains("ОДНА ТЫС") || lettersNormalized.contains("ТЫСЯЧ") -> "banknote_1000"
            lettersNormalized.contains("ПЯТЬСОТ") -> "banknote_500"
            lettersNormalized.contains("ДВЕСТИ") -> "banknote_200"
            Regex("\\bСТО\\b").containsMatchIn(lettersNormalized) -> "banknote_100"
            lettersNormalized.contains("ПЯТЬДЕСЯТ") -> "banknote_50"
            lettersNormalized.contains("ДЕСЯТЬ") -> "banknote_10"
            Regex("\\bПЯТЬ\\b").containsMatchIn(lettersNormalized) && !lettersNormalized.contains("ТЫС") -> "banknote_5"
            else -> null
        }

        val numbers = Regex("\\b(5000|2000|1000|500|200|100|50|10|5)\\b")
            .findAll(digitsNormalized)
            .map { it.value }
            .toSet()

        val digitLabel = when {
            "5000" in numbers -> "banknote_5000"
            "2000" in numbers -> "banknote_2000"
            "1000" in numbers -> "banknote_1000"
            "500" in numbers -> "banknote_500"
            "200" in numbers -> "banknote_200"
            "100" in numbers -> "banknote_100"
            "50" in numbers -> "banknote_50"
            "10" in numbers -> "banknote_10"
            "5" in numbers -> "banknote_5"
            else -> null
        }

        if (wordLabel != null && digitLabel != null && wordLabel == digitLabel) {
            return wordLabel
        }

        if (wordLabel != null && wordLabel != "banknote_5") {
            return wordLabel
        }

        if (digitLabel != null && hasBankMarker) {
            return digitLabel
        }

        return null
    }

    fun close() {
        try {
            tessApi?.recycle()
        } catch (_: Throwable) {}
        tessApi = null
    }
}
