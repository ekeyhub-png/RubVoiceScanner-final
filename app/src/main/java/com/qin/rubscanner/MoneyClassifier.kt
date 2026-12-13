package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream

data class ClassificationResult(
    val label: String,
    val confidence: Float,
    val rawText: String = ""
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
            val prepared = toHighContrastGrayscale(bitmap)
            api.setImage(prepared)
            val raw = api.utF8Text ?: ""
            if (prepared !== bitmap) {
                prepared.recycle()
            }

            val cleaned = raw.uppercase()
                .replace('Ё', 'Е')
                .replace(Regex("[^А-Я0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

            val detectedLabel = matchBanknoteFromText(cleaned)
            if (detectedLabel != null) {
                ClassificationResult(detectedLabel, 0.95f, cleaned)
            } else {
                ClassificationResult("background", 0.1f, cleaned)
            }
        } catch (e: Throwable) {
            initError = "OCR error: ${e.message}"
            null
        }
    }

    private fun toHighContrastGrayscale(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint()

        // Перевод в ч/б и лёгкое усиление контраста для потёртых купюр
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

    private fun matchBanknoteFromText(text: String): String? {
        if (text.isEmpty()) return null

        // Признаки того, что перед камерой именно российская купюра, а не случайный ценник
        val hasCurrencyMarker =
            text.contains("БАНК") ||
            text.contains("РОССИ") ||
            text.contains("БИЛЕТ") ||
            text.contains("РУБЛ") ||
            text.contains("ТЫСЯЧ")

        // 1. Поиск номинала словами (прописью) — самый надёжный признак
        val wordLabel = when {
            text.contains("ПЯТЬ ТЫСЯЧ") || text.contains("ПЯТЬ ТЫС") -> "banknote_5000"
            text.contains("ДВЕ ТЫСЯЧ") || text.contains("ДВЕ ТЫС") -> "banknote_2000"
            text.contains("ОДНА ТЫСЯЧ") || text.contains("ТЫСЯЧА") -> "banknote_1000"
            text.contains("ПЯТЬСОТ") -> "banknote_500"
            text.contains("ДВЕСТИ") -> "banknote_200"
            text.contains("СТО РУБ") || Regex("\\bСТО\\b").containsMatchIn(text) -> "banknote_100"
            text.contains("ПЯТЬДЕСЯТ") -> "banknote_50"
            text.contains("ДЕСЯТЬ") -> "banknote_10"
            text.contains("ПЯТЬ РУБ") -> "banknote_5"
            else -> null
        }

        // 2. Поиск номинала цифрами (отдельные числа)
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

        // Сверка:
        // а) Если совпали и слово, и цифра — 100% попадание
        if (wordLabel != null && digitLabel != null && wordLabel == digitLabel) {
            return wordLabel
        }
        // б) Если чётко прочиталось слово номинала (например «ДВЕ ТЫСЯЧИ» или «ПЯТЬСОТ»)
        if (wordLabel != null) {
            return wordLabel
        }
        // в) Если прочиталась цифра И рядом есть слово «БАНКА» / «РОССИИ» / «РУБЛЕЙ» / «БИЛЕТ»
        if (digitLabel != null && hasCurrencyMarker) {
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
