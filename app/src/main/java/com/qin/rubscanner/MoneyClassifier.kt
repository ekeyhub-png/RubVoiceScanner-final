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
                // Разрешаем распознавать только заглавные русские буквы, цифры и пробелы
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

            val detectedLabel = matchBanknoteStrict(cleaned)
            if (detectedLabel != null) {
                ClassificationResult(detectedLabel, 0.98f, cleaned)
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

        // 1. Стоп-слова: если в кадре ценник, чек или этикетка — сразу отбрасываем
        val antiBanknoteWords = listOf(
            "ЦЕНА", "АКЦИЯ", "СКИДКА", "ИТОГО", "СУММА", "ЧЕК", "КАССА",
            "АРТИКУЛ", "МАССА", "СОСТАВ", "ГОДЕН", "ДАТА", "ТЕЛ", "ИНН"
        )
        if (antiBanknoteWords.any { text.contains(it) }) {
            return null
        }

        // 2. Строгие маркеры подлинной российской банкноты (их не бывает на ценниках)
        val hasBankMarker =
            text.contains("БИЛЕТ") ||
            text.contains("БАНКА") ||
            text.contains("РОССИ") ||
            text.contains("ПОДДЕЛК") ||
            text.contains("ПРЕСЛЕД") ||
            text.contains("ЗАКОНОМ")

        val hasRublesWord = text.contains("РУБЛ")

        // 3. Поиск номинала словами (с учётом возможных потертых букв на краях)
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

        // 4. Поиск номинала цифрами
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

        // Правила допуска (проходит только реальная купюра):
        // Правило 1: Слово и цифра совпали (например, «ДВЕ ТЫСЯЧИ» и «2000») — безошибочно
        if (wordLabel != null && digitLabel != null && wordLabel == digitLabel) {
            return wordLabel
        }

        // Правило 2: Если слово и цифра спорят (например, край нуля обрезан: «ПЯТЬ ТЫСЯЧ» и «500») — верим слову
        if (wordLabel != null && (hasBankMarker || hasRublesWord || wordLabel.endsWith("000") || wordLabel == "banknote_500" || wordLabel == "banknote_200" || wordLabel == "banknote_50")) {
            return wordLabel
        }

        // Правило 3: Голая цифра срабатывает ТОЛЬКО если рядом есть строгий маркер Банка России («БИЛЕТ», «БАНКА», «РОССИИ», «ЗАКОНОМ»)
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
