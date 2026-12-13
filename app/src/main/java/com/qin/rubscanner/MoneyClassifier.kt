package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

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
                api.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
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
            // 1. Уменьшаем кадр до ~960px по длинной стороне для быстрой и чёткой работы
            val workBitmap = downscaleBitmap(bitmap, 960)
            val w = workBitmap.width
            val h = workBitmap.height

            // 2. Ищем главную рамку — область самой купюры в руке / на фоне
            val banknoteRegion = detectBanknoteRegion(workBitmap)
            val banknoteRectF = RectF(banknoteRegion)

            // Вырезаем саму купюру, чтобы рука и фон не мешали чтению
            val cropped = Bitmap.createBitmap(
                workBitmap,
                banknoteRegion.left,
                banknoteRegion.top,
                banknoteRegion.width().coerceAtLeast(10),
                banknoteRegion.height().coerceAtLeast(10)
            )

            // 3. Читаем ТОЛЬКО крупные цифры и крупный текст внутри купюры (0°, 180°, 90°, 270°)
            val angles = intArrayOf(0, 180, 90, 270)
            var bestFallback: ClassificationResult? = null

            for (angle in angles) {
                val oriented = if (angle == 0) cropped else rotateBitmap(cropped, angle)
                val pass = runLargeTextPass(
                    api = api,
                    source = oriented,
                    angle = angle,
                    offsetLeft = banknoteRegion.left.toFloat(),
                    offsetTop = banknoteRegion.top.toFloat(),
                    cropW = cropped.width.toFloat(),
                    cropH = cropped.height.toFloat(),
                    banknoteRect = banknoteRectF,
                    fullWidth = w,
                    fullHeight = h
                )
                if (oriented !== cropped) {
                    oriented.recycle()
                }

                if (pass.label != "background") {
                    cropped.recycle()
                    if (workBitmap !== bitmap) workBitmap.recycle()
                    return pass
                }

                if (bestFallback == null || pass.boxes.size > bestFallback.boxes.size) {
                    bestFallback = pass
                }
            }

            cropped.recycle()
            if (workBitmap !== bitmap) workBitmap.recycle()
            bestFallback
        } catch (e: Throwable) {
            initError = "OCR error: ${e.message}"
            null
        }
    }

    /**
     * Поиск прямоугольной области купюры (главной рамки) по градиентам и цветовой насыщенности,
     * отсекающей однотонный фон или руку по краям.
     */
    private fun detectBanknoteRegion(bmp: Bitmap): Rect {
        val w = bmp.width
        val h = bmp.height
        val step = 6

        val rowEnergy = FloatArray(h)
        val colEnergy = FloatArray(w)
        var totalEnergy = 0f
        var sampleCount = 0

        for (y in step until (h - step) step step) {
            for (x in step until (w - step) step step) {
                val c = bmp.getPixel(x, y)
                val cRight = bmp.getPixel(x + step, y)
                val cDown = bmp.getPixel(x, y + step)

                val lum = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
                val lumR = (Color.red(cRight) * 3 + Color.green(cRight) * 6 + Color.blue(cRight)) / 10
                val lumD = (Color.red(cDown) * 3 + Color.green(cDown) * 6 + Color.blue(cDown)) / 10

                // Высокая плотность мелких штрихов и контраста характерна для печатного рисунка купюры
                val edge = (abs(lum - lumR) + abs(lum - lumD)).toFloat()
                rowEnergy[y] += edge
                colEnergy[x] += edge
                totalEnergy += edge
                sampleCount++
            }
        }

        if (sampleCount == 0 || totalEnergy <= 0f) {
            return fallbackCenterRect(w, h)
        }

        val avgRow = (totalEnergy / (h / step.toFloat())) * 0.72f
        val avgCol = (totalEnergy / (w / step.toFloat())) * 0.72f

        var top = 0
        while (top < h - step && rowEnergy[top] < avgRow) top += step

        var bottom = h - 1
        while (bottom > top + step && rowEnergy[bottom] < avgRow) bottom -= step

        var left = 0
        while (left < w - step && colEnergy[left] < avgCol) left += step

        var right = w - 1
        while (right > left + step && colEnergy[right] < avgCol) right -= step

        // Добавляем небольшой отступ наружу (4%), чтобы цифры у самого края купюры не обрезались
        val padX = (w * 0.04f).toInt()
        val padY = (h * 0.04f).toInt()
        left = (left - padX).coerceIn(0, w - 1)
        right = (right + padX).coerceIn(left + 1, w)
        top = (top - padY).coerceIn(0, h - 1)
        bottom = (bottom + padY).coerceIn(top + 1, h)

        val rectW = right - left
        val rectH = bottom - top

        // Если найденная область слишком маленькая или заняла вообще весь экран без границ — берём центральную зону
        if (rectW < w * 0.30f || rectH < h * 0.25f) {
            return fallbackCenterRect(w, h)
        }

        return Rect(left, top, right, bottom)
    }

    private fun fallbackCenterRect(w: Int, h: Int): Rect {
        val marginX = (w * 0.07f).toInt()
        val marginY = (h * 0.12f).toInt()
        return Rect(marginX, marginY, w - marginX, h - marginY)
    }

    private fun runLargeTextPass(
        api: TessBaseAPI,
        source: Bitmap,
        angle: Int,
        offsetLeft: Float,
        offsetTop: Float,
        cropW: Float,
        cropH: Float,
        banknoteRect: RectF,
        fullWidth: Int,
        fullHeight: Int
    ): ClassificationResult {
        api.setImage(source)

        val boxes = mutableListOf<DetectedTextBox>()
        val largeTokens = mutableListOf<String>()
        val rotW = source.width.toFloat()
        val rotH = source.height.toFloat()

        // Фильтр ТОЛЬКО крупных символов:
        // высота знака должна быть не меньше 4.5% от меньшей стороны купюры (отсекаем весь мелкий шрифт)
        val minLargeHeight = minOf(cropW, cropH) * 0.045f
        val maxLargeHeight = maxOf(cropW, cropH) * 0.55f

        val iterator = api.resultIterator
        if (iterator != null) {
            iterator.begin()
            do {
                val word = iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                    ?.uppercase()
                    ?.replace('Ё', 'Е')
                    ?.replace(Regex("[^А-Я0-9]"), "")
                    ?.trim() ?: ""

                val rect = iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                if (word.isNotEmpty() && rect != null) {
                    val hPx = rect.height().toFloat()
                    if (hPx in minLargeHeight..maxLargeHeight) {
                        val inCrop = mapRectBack(RectF(rect), angle, rotW, rotH)
                        val inFullFrame = RectF(
                            inCrop.left + offsetLeft,
                            inCrop.top + offsetTop,
                            inCrop.right + offsetLeft,
                            inCrop.bottom + offsetTop
                        )
                        largeTokens.add(word)
                        boxes.add(
                            DetectedTextBox(
                                rect = inFullFrame,
                                text = word,
                                isMatchedKeyword = isBanknoteToken(word)
                            )
                        )
                    }
                }
            } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            iterator.delete()
        }

        val cleaned = largeTokens.joinToString(" ")
        val detectedLabel = matchBanknoteLargeOnly(cleaned)

        return if (detectedLabel != null) {
            ClassificationResult(detectedLabel, 0.96f, cleaned, banknoteRect, boxes, fullWidth, fullHeight)
        } else {
            ClassificationResult("background", 0.1f, cleaned, banknoteRect, boxes, fullWidth, fullHeight)
        }
    }

    private fun downscaleBitmap(src: Bitmap, maxSide: Int): Bitmap {
        val currentMax = maxOf(src.width, src.height)
        if (currentMax <= maxSide) return src
        val scale = maxSide.toFloat() / currentMax.toFloat()
        val newW = (src.width * scale).toInt().coerceAtLeast(1)
        val newH = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    private fun mapRectBack(r: RectF, angle: Int, rotW: Float, rotH: Float): RectF {
        return when (angle) {
            180 -> RectF(rotW - r.right, rotH - r.bottom, rotW - r.left, rotH - r.top)
            90 -> RectF(r.top, rotW - r.right, r.bottom, rotW - r.left)
            270 -> RectF(rotH - r.bottom, r.left, rotH - r.top, r.right)
            else -> r
        }
    }

    private fun isBanknoteToken(word: String): Boolean {
        val keywords = listOf(
            "БИЛЕТ", "БАНК", "РОССИ", "РУБЛ", "ТЫС", "ПЯТЬ", "ДВЕ", "ОДНА",
            "ПЯТЬСОТ", "ДВЕСТИ", "СТО", "ПЯТЬДЕСЯТ", "ДЕСЯТЬ",
            "5000", "2000", "1000", "500", "200", "100", "50", "10", "5"
        )
        return keywords.any { word.contains(it) }
    }

    private fun rotateBitmap(src: Bitmap, angle: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(angle.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun matchBanknoteLargeOnly(text: String): String? {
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

        // 1. Крупное слово номинала + крупная цифра совпали
        if (wordLabel != null && digitLabel != null && wordLabel == digitLabel) {
            return wordLabel
        }

        // 2. Уникальное крупное слово номинала прописью («ПЯТЬСОТ», «ДВЕ ТЫСЯЧИ», «ПЯТЬ ТЫСЯЧ» и т.д.)
        if (wordLabel != null && wordLabel != "banknote_5") {
            return wordLabel
        }

        // 3. Крупная цифра номинала внутри главной рамки купюры
        // (для многозначных 5000/2000/1000/500/200/100/50 внутри рамки купюры или при наличии маркера БАНК/РОССИИ/РУБЛЕЙ)
        if (digitLabel != null) {
            if (hasBankMarker || digitLabel != "banknote_5" && digitLabel != "banknote_10") {
                return digitLabel
            }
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
