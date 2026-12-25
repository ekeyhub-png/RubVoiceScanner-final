package com.qin.rubscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {

    @Test
    fun percentWordsDeclension() {
        assertEquals("девяносто девять процентов", SpeechText.percentWords(99))
        assertEquals("семьдесят пять процентов", SpeechText.percentWords(75))
        assertEquals("один процент", SpeechText.percentWords(1))
        assertEquals("двадцать два процента", SpeechText.percentWords(22))
        assertEquals("сорок один процент", SpeechText.percentWords(41))
        assertEquals("сто процентов", SpeechText.percentWords(100))
        assertEquals("одиннадцать процентов", SpeechText.percentWords(11))
    }

    @Test
    fun nominalWordsForAllVersions() {
        assertEquals("тысяча рублей", SpeechText.nominalWords("banknote_1000_1997"))
        assertEquals("тысяча рублей", SpeechText.nominalWords("banknote_1000_2025"))
        assertEquals("пятьсот рублей", SpeechText.nominalWords("banknote_500"))
        assertEquals("пять тысяч рублей", SpeechText.nominalWords("banknote_5000_2023"))
        assertEquals("две тысячи рублей", SpeechText.nominalWords("banknote_2000"))
        assertEquals(null, SpeechText.nominalWords("background"))
    }

    @Test
    fun confidentPhrase() {
        val spoken = SpeechText.confidentSpoken("banknote_1000_2025", 99)!!
        assertEquals(
            "Тысяча рублей, девяносто девять процентов. Нажмите ОК для следующего сканирования",
            spoken
        )
        val visible = SpeechText.confidentVisible("banknote_1000_2025", 99)!!
        assertEquals("Тысяча рублей (99%). ОК — следующая, другая кнопка — выход", visible)
    }

    @Test
    fun unsurePhrase() {
        val spoken = SpeechText.unsureSpoken("banknote_500", 75)!!
        assertEquals(
            "Возможно, пятьсот рублей, семьдесят пять процентов. Нажмите ОК для повтора",
            spoken
        )
        val visible = SpeechText.unsureVisible("banknote_500", 75)!!
        assertEquals("Возможно, пятьсот рублей (75%). ОК — повтор, другая кнопка — выход", visible)
    }

    @Test
    fun tooClosePhrase() {
        assertTrue(SpeechText.tooCloseSpoken().contains("Отведите купюру дальше"))
        assertEquals("Не распознано. Отведите купюру дальше (ОК — повтор)", SpeechText.tooCloseVisible())
    }

    @Test
    fun spokenPhrasesDoNotMentionExitButton() {
        val spoken = listOf(
            SpeechText.confidentSpoken("banknote_1000_2025", 99)!!,
            SpeechText.unsureSpoken("banknote_500", 75)!!,
            SpeechText.tooCloseSpoken(),
            SpeechText.notRecognizedSpoken()
        )
        for (s in spoken) {
            assertTrue("Лишняя подсказка про выход в озвучке: $s", !s.contains("другую кнопку"))
            assertTrue(s.contains("ОК"))
        }
    }
}
