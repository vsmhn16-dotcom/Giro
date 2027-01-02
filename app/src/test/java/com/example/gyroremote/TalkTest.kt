package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class TalkTest {
    private val me = listOf("Степан")
    private val rnd = Random(1)
    private fun say(s: String, state: Talk.State = Talk.State(name = "Степан"), own: List<Pair<String, String>> = emptyList()) = Talk.answer(s, me, state, own, rnd)

    @Test
    fun talks() {
        assertTrue(say("Степане, шо ти робиш?")!!.isNotEmpty())
        assertTrue(say("а що нового, Степане")!!.isNotEmpty())
        assertTrue(say("Степан скажи будь ласка як справи")!!.isNotEmpty())
        assertEquals("Зараз 21 година 5 хвилин.", say("Степан котра година", Talk.State(hour = 21, minute = 5)))
        assertEquals("Сьогодні субота, 2 січня.", say("Степан який сьогодні день", Talk.State(day = "субота", date = "2 січня")))
        assertTrue(say("Степан що ти робиш", Talk.State(driving = "до точки Кухня"))!!.contains("Кухня"))
        assertTrue(say("Степан що нового", Talk.State(trips = 3, points = listOf("А", "Б")))!!.let { "3 рази" in it && "2 точки" in it })
        assertEquals("Буде 56.", say("Степан скільки буде 7 помножити на 8"))
        assertEquals("Буде 56.", say("Степане сім помножити на вісім"))
        assertEquals("Буде мінус 3.", say("Степан 2 - 5"))
        assertEquals("Приблизно 3.3.", say("Степан скільки буде 10 поділити на 3"))
        assertEquals(null, say("Степан купи хліба і молока"))
        assertEquals(null, say("Степан поїдь до магазину"))
        // свої запитання - головніші
        val own = listOf("хто найкраща бабуся" to "Бабуся Галя!", "як справи" to "Мої справи - таємниця.")
        assertEquals("Бабуся Галя!", say("Степане хто найкраща бабуся", own = own))
        assertEquals("Мої справи - таємниця.", say("як справи Степан", own = own))
        // двічі поспіль не повторюється
        var last = ""
        repeat(30) {
            val a = Talk.answer("розкажи анекдот", me, Talk.State(), emptyList(), rnd, last)!!
            assertTrue(a != last)
            last = a
        }
    }

    /** Розмова не стає командою, команда не стає розмовою, відповіді робота не зупиняють. */
    @Test
    fun doesNotMixWithCommands() {
        for (q in Talk.phrases(emptyList())) {
            val h = Commands.parse("степан $q", me, true, listOf("Кухня", "Б"))
            assertTrue("«$q» сплутав із ${h?.ask}", h == null || h.ask == Ask.HELLO)
            assertTrue("не відповів: $q", say("степан $q") != null)
        }
        for (r in Commands.TABLE) if (r.group == "Розмова" && r.say.startsWith("Робот")) for (q in r.say.removePrefix("Робот, ").split("/")) assertTrue(q, say("степан ${q.trim()}") != null)
        val states = listOf(Talk.State(), Talk.State(battery = 9, lastAlarm = "сильний нахил", trips = 1, lastTrip = "на місці", floorM2 = 13.0), Talk.State(driving = "периметр", motors = true), Talk.State(motors = true), Talk.State(online = true, charging = true, points = listOf("Б"), speed = "1 кілометр на годину"))
        for (s in states) for (a in Talk.everything(s)) assertTrue("зупинить себе: $a", !Commands.isStop(a))
    }
}
