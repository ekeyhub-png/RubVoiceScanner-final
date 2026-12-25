package com.qin.rubscanner

/**
 * Формирование русских фраз для озвучки и экрана.
 * Формат: «Тысяча рублей, девяносто девять процентов. …» / «Возможно, пятьсот рублей, семьдесят пять процентов. …»
 */
object SpeechText {

    private val UNITS = arrayOf(
        "ноль", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять",
        "десять", "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
        "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать"
    )
    private val TENS = arrayOf(
        "", "", "двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят", "семьдесят", "восемьдесят", "девяносто"
    )

    fun extractNominal(rawLabel: String): String? {
        val clean = rawLabel.trim().lowercase()
        if (clean.contains("background") || clean.contains("none") || clean.contains("empty")) return null
        return Regex("^(\\d+)").find(
            clean.removePrefix("banknote_").removePrefix("bancnote_").trim()
        )?.groupValues?.get(1)
    }

    /** Номинал строчными словами: «пятьсот рублей», «тысяча рублей». */
    fun nominalWords(rawLabel: String): String? {
        return when (extractNominal(rawLabel)) {
            "5" -> "пять рублей"
            "10" -> "десять рублей"
            "50" -> "пятьдесят рублей"
            "100" -> "сто рублей"
            "200" -> "двести рублей"
            "500" -> "пятьсот рублей"
            "1000" -> "тысяча рублей"
            "2000" -> "две тысячи рублей"
            "5000" -> "пять тысяч рублей"
            else -> null
        }
    }

    fun numberWords(n: Int): String {
        return when {
            n in 0..19 -> UNITS[n]
            n == 100 -> "сто"
            n in 20..99 -> {
                val t = TENS[n / 10]
                val u = n % 10
                if (u == 0) t else "$t ${UNITS[u]}"
            }
            else -> n.toString()
        }
    }

    fun percentWord(n: Int): String {
        val mod100 = n % 100
        val mod10 = n % 10
        return when {
            mod100 in 11..14 -> "процентов"
            mod10 == 1 -> "процент"
            mod10 in 2..4 -> "процента"
            else -> "процентов"
        }
    }

    /** «девяносто девять процентов», «семьдесят пять процентов». */
    fun percentWords(percent: Int): String {
        val p = percent.coerceIn(0, 100)
        return "${numberWords(p)} ${percentWord(p)}"
    }

    private fun capitalize(s: String): String {
        if (s.isEmpty()) return s
        return s[0].uppercaseChar() + s.substring(1)
    }

    fun confidentSpoken(rawLabel: String, percent: Int): String? {
        val nominal = nominalWords(rawLabel) ?: return null
        return "${capitalize(nominal)}, ${percentWords(percent)}. " +
            "Нажмите ОК для следующего сканирования или другую кнопку для выхода"
    }

    fun confidentVisible(rawLabel: String, percent: Int): String? {
        val nominal = nominalWords(rawLabel) ?: return null
        return "${capitalize(nominal)} ($percent%). ОК — следующая, другая кнопка — выход"
    }

    fun unsureSpoken(rawLabel: String, percent: Int): String? {
        val nominal = nominalWords(rawLabel) ?: return null
        return "Возможно, $nominal, ${percentWords(percent)}. " +
            "Нажмите ОК для повтора или другую кнопку для выхода"
    }

    fun unsureVisible(rawLabel: String, percent: Int): String? {
        val nominal = nominalWords(rawLabel) ?: return null
        return "Возможно, $nominal ($percent%). ОК — повтор, другая кнопка — выход"
    }

    fun tooCloseSpoken(): String =
        "Не распознано. Отведите купюру дальше. Нажмите ОК для повтора или другую кнопку для выхода"

    fun tooCloseVisible(): String = "Не распознано. Отведите купюру дальше (ОК — повтор)"

    fun notRecognizedSpoken(): String =
        "Номинал не распознан. Нажмите ОК для повтора или другую кнопку для выхода"

    fun notRecognizedVisible(): String = "Номинал не распознан (ОК — повтор)"
}
