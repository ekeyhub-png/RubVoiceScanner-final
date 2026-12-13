package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream

data class DetectedTextBox(
    val rect: RectF,
    val text: String,
    val isMatchedKeyword: Boolean
)

data class ClassificationResult(
    val label: String,
    val confidence: Float,
    val rawText: String = "",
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
                // PSM_AUTO стабильнее собирает крупные цифры и заголовки купюры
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
            // Сжимаем до ~800px по длинной стороне: крупные цифры перестают казаться Tesseract'у графикой,
            // а мелкий фоновый шрифт и микротекст исчезают
            val normalized = downscaleForLargeFont(bitmap, 800)

            val angles = intArrayOf(0, 180, 90, 270)
            var bestFallback: ClassificationResult? = null

            for (angle in angles) {
                val oriented = if (angle == 0) normalized else rotateBitmap(normalized, angle)
                val pass = runOcrPass(api, oriented, angle, normalized.width, normalized.height)
                if (oriented !== normalized) {
                    oriented.recycle()
                }

                if (pass.label != "background") {
                    if (normalized !== bitmap) normalized.recycle()
                    return pass
                }

                if (bestFallback == null || pass.rawText.length > bestFallback.rawText.length) {
                    bestFallback = pass
                }
            }

            if (normalized !== bitmap) normalized.recycle()
            bestFallback
        } catch (e: Throwable) {
            initError = "OCR error: ${e.message}"
            null
        }
    }

    private fun downscaleForLargeFont(src: Bitmap, maxSide: Int): Bitmap {
        val currentMax = maxOf(src.width, src.height)
        if (currentMax <= maxSide) return src
        val scale = maxSide.toFloat() / currentMax.toFloat()
        val newW = (src.width * scale).toInt().coerceAtLeast(1)
        val newH = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    private fun runOcrPass(
        api: TessBaseAPI,
        source: Bitmap,
        angle: Int,
        origWidth: Int,
        origHeight: Int
    ): ClassificationResult {
        api.setImage(source)

        val boxes = mutableListOf<DetectedTextBox>()
        val validWords = mutableListOf<String>()
        val w = source.width.toFloat()
        val h = source.height.toFloat()

        // Минимальная высота рамки слова (3.2% от меньшей стороны кадра) — отсекаем микротекст и шум
        val minBoxHeight = minOf(w, h) * 0.032f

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
                if (word.isNotEmpty() && rect != null && rect.height() >= minBoxHeight) {
                    val mappedRect = mapRectBack(RectF(rect), angle, w, h)
                    validWords.add(word)
                    boxes.add(
                        DetectedTextBox(
                            rect = mappedRect,
                            text = word,
                            isMatchedKeyword = isBanknoteToken(word)
                        )
                    )
                }
            } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            iterator.delete()
        }

        val cleaned = validWords.joinToString(" ")
        val detectedLabel = matchBanknoteSmart(cleaned)

        return if (detectedLabel != null) {
            ClassificationResult(detectedLabel, 0.96f, cleaned, boxes, origWidth, origHeight)
        } else {
            ClassificationResult("background", 0.1f, cleaned, boxes, origWidth, origHeight)
        }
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
            "ПЯТЬСОТ", "ДВЕСТИ", "СТО", "ПЯТЬДЕСЯТ", "ДЕСЯТЬ", "ЗАКОН", "ПОДДЕЛ",
            "5000", "2000", "1000", "500", "200", "100", "50", "10", "5"
        )
        return keywords.any { word.contains(it) }
    }

    private fun rotateBitmap(src: Bitmap, angle: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(angle.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun matchBanknoteSmart(text: String): String? {
        if (text.length < 3) return null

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
            lettersNormalized.contains("ПОДДЕЛ") ||
            lettersNormalized.contains("ПРЕСЛЕД") ||
            lettersNormalized.contains("ЗАКОН")

        val hasRublesWord = lettersNormalized.contains("РУБЛ")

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

        if (wordLabel != null && (hasBankMarker || hasRublesWord || wordLabel != "banknote_5")) {
            return wordLabel
        }

        if (digitLabel != null && (hasBankMarker || hasRublesWord)) {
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
