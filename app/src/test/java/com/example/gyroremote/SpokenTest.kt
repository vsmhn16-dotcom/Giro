package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenTest {
    @Test
    fun numbersBecomeWords() {
        assertEquals("зараз двадцять одна година п'ять хвилин.", Spoken.words("Зараз 21 година 5 хвилин."))
        assertEquals("сьогодні субота, друге січня.", Spoken.words("Сьогодні субота, 2 січня."))
        assertEquals("тридцять перше грудня", Spoken.words("31 грудня"))
        assertEquals("важу близько десять кілограмів", Spoken.words("Важу близько 10 кілограмів"))
        assertEquals("буде п'ятдесят шість.", Spoken.words("Буде 56."))
        assertEquals("приблизно три і три.", Spoken.words("Приблизно 3.3."))
        assertEquals("дві точки, два метри", Spoken.words("2 точки, 2 метри"))
        assertEquals("заряд сорок сім відсотків", Spoken.words("Заряд 47%"))
        assertEquals("одна тисяча двісті тридцять чотири", Spoken.number(1234))
        assertEquals("двадцять дві тисячі", Spoken.number(22000))
        assertEquals("гіроробот", Spoken.words("GiroRobot").replace("гірорóбот", "гіроробот"))
    }

    @Test
    fun signsKnownToModel() {
        // «й» модель знає як «и» з дужкою
        assertEquals(listOf(1L, 0L, 22L, 0L, 46L, 0L, 2L), Spoken.signs("й").toList())
        assertEquals(listOf("привіт. я робот степан.", "їду до точки кухня, два метри."), Spoken.sentences("Привіт. Я робот Степан. Їду до точки кухня, 2 метри."))
        // усе, що робот уміє сказати, складається лише зі знайомих знаків і не порожнє
        for (a in Talk.everything(Talk.State(points = listOf("Б"), floorM2 = 13.0, trips = 2, lastTrip = "на місці")) + Commands.TABLE.map { it.reply }) {
            val s = Spoken.sentences(a)
            assertTrue(a, s.isNotEmpty())
            for (p in s) assertTrue(p, p.all { it.isLetter() || it in " !',-.:;?—" } && Spoken.signs(p).size > 6)
        }
    }

    /** Непарний буфер телефон відкидає: «Invalid audio buffer size». */
    @Test
    fun bufferIsEven() {
        for (least in listOf(-2, 0, 3528, 7057, 22049, 22051, 30001)) {
            val b = Spoken.buffer(least, rate)
            assertEquals(0, b % 2)
            assertTrue(b >= least && b >= rate)
        }
    }

    private val rate = 22050
}
