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
                // PSM_SPARSE_TEXT лучше находит разрозненные цифры и надписи даже на части купюры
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
            // Оптимальный размер ~960px по длинной стороне: крупные и средние цифры читаются стабильно
            val workBitmap = downscaleBitmap(bitmap, 960)
            val w = workBitmap.width
            val h = workBitmap.height

            val angles = intArrayOf(0, 180, 90, 270)
            var bestFallback: ClassificationResult? = null

            for (angle in angles) {
                val oriented = if (angle == 0) workBitmap else rotateBitmap(workBitmap, angle)
                val pass = runTextPass(
                    api = api,
                    source = oriented,
                    angle = angle,
                    fullWidth = w,
                    fullHeight = h
                )
                if (oriented !== workBitmap) {
                    oriented.recycle()
                }

                if (pass.label != "background") {
                    if (workBitmap !== bitmap) workBitmap.recycle()
                    return pass
                }

                if (bestFallback == null || pass.boxes.size > bestFallback.boxes.size) {
                    bestFallback = pass
                }
            }

            if (workBitmap !== bitmap) workBitmap.recycle()
            bestFallback
        } catch (e: Throwable) {
            initError = "OCR error: ${e.message}"
            null
        }
    }

    private fun runTextPass(
        api: TessBaseAPI,
        source: Bitmap,
        angle: Int,
        fullWidth: Int,
        fullHeight: Int
    ): ClassificationResult {
        api.setImage(source)

        val boxes = mutableListOf<DetectedTextBox>()
        val validTokens = mutableListOf<String>()
        val rotW = source.width.toFloat()
        val rotH = source.height.toFloat()

        // Порог 2.2% от меньшей стороны (~16 px на 960x720):
        // отсекает только микротекст, при этом ловит и номинал, и надписи купюры с 20-25 см
        val minHeight = minOf(fullWidth, fullHeight) * 0.022f
        val maxHeight = maxOf(fullWidth, fullHeight) * 0.55f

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
                    if (hPx in minHeight..maxHeight) {
                        val mappedRect = mapRectBack(RectF(rect), angle, rotW, rotH)
                        validTokens.add(word)
                        boxes.add(
                            DetectedTextBox(
                                rect = mappedRect,
                                text = word,
                                isMatchedKeyword = isBanknoteToken(word)
                            )
                        )
                    }
                }
            } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            iterator.delete()
        }

        val cleaned = validTokens.joinToString(" ")
        val detectedLabel = matchBanknoteFromPartOrFull(cleaned)

        return if (detectedLabel != null) {
            ClassificationResult(detectedLabel, 0.96f, cleaned, null, boxes, fullWidth, fullHeight)
        } else {
            ClassificationResult("background", 0.1f, cleaned, null, boxes, fullWidth, fullHeight)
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

    private fun matchBanknoteFromPartOrFull(text: String): String? {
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
            lettersNormalized.contains("РУБЛ") ||
            lettersNormalized.contains("ПОДДЕЛ") ||
            lettersNormalized.contains("ЗАКОН")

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

        // 1. Совпали и слово, и цифра
        if (wordLabel != null && digitLabel != null && wordLabel == digitLabel) {
            return wordLabel
        }

        // 2. Уникальное слово номинала прописью («ПЯТЬСОТ», «ДВЕ ТЫСЯЧИ», «ПЯТЬ ТЫСЯЧ» и т.д.)
        if (wordLabel != null && wordLabel != "banknote_5") {
            return wordLabel
        }

        // 3. Цифра номинала + любое слово купюры («БАНКА», «РОССИИ», «БИЛЕТ», «РУБЛЕЙ»)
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
