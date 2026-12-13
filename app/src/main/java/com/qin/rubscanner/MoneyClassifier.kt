package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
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
            initError = "${e.javaClass.simpleName}:${e.message}"
        }
    }

    fun isReady(): Boolean = tessApi != null

    fun classify(bitmap: Bitmap): ClassificationResult? {
        val api = tessApi ?: return null

        return try {
            // Проход 1: обычное положение (0°)
            val normalPass = runOcrPass(api, bitmap, isUpsideDown = false)
            if (normalPass.label != "background") {
                return normalPass
            }

            // Проход 2: если купюра подана вверх ногами — поворачиваем кадр на 180°
            val rotated180 = rotate180(bitmap)
            val upsideDownPass = runOcrPass(api, rotated180, isUpsideDown = true)
            if (rotated180 !== bitmap) {
                rotated180.recycle()
            }

            if (upsideDownPass.label != "background") {
                return upsideDownPass
            }

            // Возвращаем тот проход, где удалось прочитать больше осмысленных символов
            if (upsideDownPass.rawText.length > normalPass.rawText.length) {
                upsideDownPass
            } else {
                normalPass
            }
        } catch (e: Throwable) {
            initError = "OCR error: ${e.message}"
            null
        }
    }

    private fun runOcrPass(
        api: TessBaseAPI,
        source: Bitmap,
        isUpsideDown: Boolean
    ): ClassificationResult {
        val prepared = toHighContrastGrayscale(source)
        api.setImage(prepared)
        val raw = api.utF8Text ?: ""

        val boxes = mutableListOf<DetectedTextBox>()
        val w = source.width.toFloat()
        val h = source.height.toFloat()

        // Собираем координаты всех распознанных слов для отрисовки рамок на экране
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
                    val mappedRect = if (isUpsideDown) {
                        // Переводим координаты перевёрнутого кадра обратно в нормальные координаты экрана
                        RectF(
                            w - rect.right.toFloat(),
                            h - rect.bottom.toFloat(),
                            w - rect.left.toFloat(),
                            h - rect.top.toFloat()
                        )
                    } else {
                        RectF(rect)
                    }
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

        if (prepared !== source) {
            prepared.recycle()
        }

        val cleaned = raw.uppercase()
            .replace('Ё', 'Е')
            .replace(Regex("[^А-Я0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val detectedLabel = matchBanknoteStrict(cleaned)
        return if (detectedLabel != null) {
            ClassificationResult(detectedLabel, 0.98f, cleaned, boxes, source.width, source.height)
        } else {
            ClassificationResult("background", 0.1f, cleaned, boxes, source.width, source.height)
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

    private fun rotate180(src: Bitmap): Bitmap {
        val matrix = Matrix().apply { postRotate(180f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun toHighContrastGrayscale(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint()

        val cm = ColorMatrix(
            floatArrayOf(
                0.45f, 0.45f, 0.45f, 0f, -25f,
                0.45f, 0.45f, 0.45f, 0f, -25f,
                0.45f, 0.45f, 0.45f, 0f, -25f,
                0f,    0f,    0f,    1f, 0f
            )
        )
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun matchBanknoteStrict(text: String): String? {
        if (text.length < 4) return null

        val antiBanknoteWords = listOf(
            "ЦЕНА", "АКЦИЯ", "СКИДКА", "ИТОГО", "СУММА", "ЧЕК", "КАССА",
            "АРТИКУЛ", "МАССА", "СОСТАВ", "ГОДЕН", "ДАТА", "ТЕЛ", "ИНН"
        )
        if (antiBanknoteWords.any { text.contains(it) }) {
            return null
        }

        val hasBankMarker =
            text.contains("БИЛЕТ") ||
            text.contains("БАНКА") ||
            text.contains("РОССИ") ||
            text.contains("ПОДДЕЛК") ||
            text.contains("ПРЕСЛЕД") ||
            text.contains("ЗАКОНОМ")

        val hasRublesWord = text.contains("РУБЛ")

        val wordLabel = when {
            text.contains("ПЯТЬ ТЫС") -> "banknote_5000"
            text.contains("ДВЕ ТЫС") -> "banknote_2000"
            text.contains("ОДНА ТЫС") || text.contains("ТЫСЯЧА") -> "banknote_1000"
            text.contains("ПЯТЬСОТ") -> "banknote_500"
            text.contains("ДВЕСТИ") -> "banknote_200"
            Regex("\\bСТО\\b").containsMatchIn(text) -> "banknote_100"
            text.contains("ПЯТЬДЕСЯТ") -> "banknote_50"
            text.contains("ДЕСЯТЬ") -> "banknote_10"
            Regex("\\bПЯТЬ\\b").containsMatchIn(text) && !text.contains("ТЫС") -> "banknote_5"
            else -> null
        }

        val numbers = Regex("\\b(5000|2000|1000|500|200|100|50|10|5)\\b")
            .findAll(text)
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

        if (wordLabel != null && (hasBankMarker || hasRublesWord || wordLabel.endsWith("000") || wordLabel == "
