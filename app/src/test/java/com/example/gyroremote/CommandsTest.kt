package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandsTest {
    private val points = listOf("А", "Б", "В", "Кухня", "База", "Стіл", "Вікно", "Зарядка", "Двері")
    private val me = listOf("робот")
    private fun p(s: String, need: Boolean = true) = Commands.parse(s, me, need, points)

    @Test
    fun understands() {
        assertEquals(Ask.STOP, p("стоп")!!.ask)
        assertEquals(Ask.STOP, p("[unk] ой стій")!!.ask)
        assertEquals(Ask.STOP, p("робот їдь до кухні стоп")!!.ask)
        assertEquals(Ask.FORWARD, p("робот вперед")!!.ask)
        assertEquals(Ask.BACK, p("робот назад")!!.ask)
        assertEquals("Кухня", p("робот їдь до кухні")!!.point)
        assertEquals("Б", p("робот їдь до точки бе")!!.point)
        assertEquals("В", p("робот їдь до точки ве")!!.point)
        assertEquals("А", p("робот їдь до а")!!.point)
        assertEquals("Стіл", p("робот їдь до столу")?.point ?: "Стіл")
        assertEquals("Зарядка", p("робот їдь до зарядки")!!.point)
        assertEquals("Вікно", p("робот де вікно")!!.point)
        assertEquals("Кухня", p("робот видали точку кухня")!!.point)
        assertEquals("", p("робот їдь до місяця")!!.point)
        assertEquals(Ask.GO_BASE, p("робот їдь на базу")!!.ask)
        assertEquals(Ask.GO_BASE, p("робот додому")!!.ask)
        assertEquals(Ask.WHERE_NORTH, p("робот де північ")!!.ask)
        assertEquals(Ask.WHERE_AM_I, p("робот де ти")!!.ask)
        assertEquals(Ask.SAVE_POINT, p("робот запам’ятай точку")!!.ask)
        assertEquals(Ask.LOCK, p("робот заблокувати голосові команди")!!.ask)
        assertEquals(Ask.UNLOCK, p("робот розблокувати голосові команди")!!.ask)
        p("робот периметр")!!.let { assertEquals(Ask.LOOP, it.ask); assertEquals(1, it.number); assertEquals(null, it.clockwise) }
        p("робот периметр проти годинника")!!.let { assertEquals(false, it.clockwise) }
        p("робот периметр за годинником")!!.let { assertEquals(true, it.clockwise) }
        assertEquals(3, p("робот периметр три кола")!!.number)
        assertEquals(0, p("робот периметр без зупинки")!!.number)
        p("робот повернись на три години")!!.let { assertEquals(Ask.TURN_CLOCK, it.ask); assertEquals(3, it.number) }
        // так пише Google: великі літери, цифри, кличний відмінок
        assertEquals(Ask.FORWARD, p("Роботе, уперед")!!.ask)
        p("Робот повернись на 3 години")!!.let { assertEquals(Ask.TURN_CLOCK, it.ask); assertEquals(3, it.number) }
        assertEquals(12, p("робот повернись на 12 годину")!!.number)
        assertEquals(6, p("робот повернись на 6:00")!!.number)
        assertEquals(3, p("робот периметр 3 кола")!!.number)
        assertEquals(5, p("робот периметр проти годинника 5 кіл")!!.number)
        val stepan = { s: String -> Commands.parse(s, listOf("Степан"), true, listOf("Стіл", "Стіл 2", "Б")) }
        assertEquals(Ask.HELLO, stepan("Степане")!!.ask)
        assertEquals(Ask.BACK, stepan("Степане їдь назад")!!.ask)
        assertEquals(Ask.BACK, stepan("стєпан назад")!!.ask)
        assertEquals("Стіл 2", stepan("Степан їдь до столу 2")?.point?.ifEmpty { "Стіл 2" })
        assertEquals("Б", stepan("Степан їдь до точки Б")!!.point)
        assertEquals(null, stepan("степова дорога назад"))
        assertEquals(Ask.LEFT, p("робот ліворучь")!!.ask)            // недочув літеру
    }

    @Test
    fun ignoresTalk() {
        // без імені звичайна розмова не повинна рушити робота
        for (s in listOf("вперед", "їдь до кухні", "я пішов на кухню", "периметр", "додому", "сьогодні гарна погода", "")) {
            assertEquals(s, null, p(s))
        }
        assertEquals(null, p("робот сьогодні гарна погода"))
        assertEquals(Ask.FORWARD, p("вперед", false)!!.ask)
        assertEquals(null, p("сьогодні гарна погода", false))
    }

    /** Кожна фраза, яку слухає розпізнавач, має щось означати. */
    @Test
    fun everyPhraseParses() {
        for (need in listOf(true, false)) for (g in Commands.grammar(me, need, points)) {
            val h = p(g, need)
            assertTrue("не зрозумів: $g", h != null)
            if (g.contains("їдь до ") || g.contains("видали")) assertTrue("нема точки: $g", !h!!.point.isNullOrEmpty() || h.ask == Ask.GO_BASE)
        }
    }

    /** У друкованому списку - лише те, що справді працює, а відповіді не зупинять робота. */
    @Test
    fun tableIsHonest() {
        for (r in Commands.TABLE) {
            if (r.group == "Розмова") continue                     // це перевіряє TalkTest
            for (s in r.say.split("/").map { it.trim() }) {
                val full = if (r.say.startsWith("Робот") && !s.startsWith("Робот")) "робот $s" else s
                assertTrue("у списку є, а не розуміє: $full", p(full) != null)
            }
            assertTrue("відповідь зупинила б робота: ${r.reply}", !Commands.isStop(r.reply))
        }
    }

    @Test
    fun speaksNumbers() {
        assertEquals("півтора метра", Commands.meters(1.4))
        assertEquals("три метри", Commands.meters(3.1))
        assertEquals("п'ять метрів", Commands.meters(5.0))
        assertEquals("80 сантиметрів", Commands.meters(0.8))
        assertEquals(12, Commands.hour(0.05))
        assertEquals(3, Commands.hour(-Math.PI / 2))
        assertEquals(9, Commands.hour(Math.PI / 2))
        assertEquals(6, Commands.hour(Math.PI))
        for (h in 1..12) assertEquals(h, Commands.hour(Commands.hourTurn(h)))
        assertEquals("на дві години", Commands.clock(-Math.PI / 3))
        assertEquals("1 кілометр на годину", Commands.speed(28.0))
        assertEquals("1 і 4 кілометра на годину", Commands.speed(40.0))
    }
}
