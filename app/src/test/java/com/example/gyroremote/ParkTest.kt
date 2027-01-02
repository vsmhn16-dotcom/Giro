package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

class ParkTest {
    private val w = 160
    private val h = 90
    private val fx = 118.0

    /** Камера на висоті 0,55 м дивиться вздовж -Z, нахилена вниз на down радіан. */
    private fun camera(down: Double): CameraPose {
        val c = cos(down).toFloat()
        val s = sin(down).toFloat()
        // X праворуч; Y угору, нахилений уперед; Z назад
        return CameraPose(floatArrayOf(1f, 0f, 0f, 0f, 0f, c, -s, 0f, 0f, s, c, 0f, 0f, 0.55f, 0f, 1f))
    }

    /** Підлога і коробка: від x0 до x1, висота top, на відстані far. */
    private fun scene(pose: CameraPose, far: Double, x0: Double, x1: Double, top: Double, rnd: Random): ShortArray {
        val out = ShortArray(w * h)
        for (v in 0 until h) for (u in 0 until w) {
            val d = pose.direction(Vec((u - 80) / fx, (v - 45) / fx, 1.0))
            var z = 4.5
            if (d.y < -0.01) z = minOf(z, -0.55 / d.y)
            if (d.z < -0.01) {
                val k = far / -d.z
                if (d.x * k in x0..x1 && 0.55 + d.y * k in 0.0..top) z = minOf(z, k)
            }
            out[v * w + u] = (z * 1000 * (1 + rnd.nextGaussian() * 0.01)).toInt().toShort()
        }
        return out
    }

    private fun see(far: Double, x0: Double, x1: Double, top: Double, down: Double): Double? {
        val o = Obstacles()
        val rnd = Random(2)
        var r: Double? = null
        repeat(3) {
            r = o.look(w, h, scene(camera(down), far, x0, x1, top, rnd), null, fx, fx, 80.0, 45.0, camera(down), Vec(0.0, 0.0, -1.0), 0.0)
        }
        return r
    }

    @Test
    fun findsWhatIsInTheWay() {
        for (down in listOf(0.0, 0.2, 0.35, -0.1)) {
            assertEquals("чиста підлога, нахил $down", null, see(9.0, -1.0, 1.0, 1.0, down))
            for (far in listOf(0.6, 1.0, 1.8)) {
                val d = see(far, -0.2, 0.2, 0.5, down)
                assertTrue("коробка за $far, нахил $down: $d", d != null && abs(d - far) < 0.15)
            }
        }
        assertEquals("збоку не заважає", null, see(1.0, 0.45, 0.9, 0.8, 0.2))
        assertEquals("килим 5 см", null, see(1.0, -0.5, 0.5, 0.05, 0.3))
    }

    @Test
    fun rule() {
        val r = ParkRule()
        assertEquals(1.0, r.clearance(null), 1e-9)
        assertEquals(1.0, r.clearance(1.5), 1e-9)
        assertEquals(0.5, r.clearance(0.8), 1e-9)
        assertEquals(0.0, r.clearance(0.35), 1e-9)
        assertEquals(0.0, r.clearance(0.45), 1e-9)         // на самій межі не смикаємось
        assertEquals(0.5, r.clearance(0.6), 1e-9)
    }

    /** Лінія на підлозі лишається на підлозі, коли робот хитається. */
    @Test
    fun linesStayOnFloor() {
        val tx = tan(0.5)
        val ty = tan(0.9)
        fun on(pitch: Double, side: Double, ahead: Double): Spot {
            val down = Math.atan2(0.55, ahead)
            val r = Math.hypot(0.55, ahead)
            val a = -down - pitch
            return Spot(((side / (r * cos(a)) / tx + 1) / 2).toFloat(), ((1 - tan(a) / ty) / 2).toFloat())
        }
        for (ahead in listOf(0.6, 1.0, 2.0)) for (up in listOf(-0.2, -0.05, 0.1, 0.25)) {
            val s = ParkLines.tilted(on(-0.2, 0.3, ahead), up, tx, ty)
            val want = on(-0.2 + up, 0.3, ahead)
            assertTrue("$ahead $up: $s $want", abs(s.x - want.x) < 0.002 && abs(s.y - want.y) < 0.002)
        }
        val p = ParkLines()
        p.move(0, Spot(0.2f, 0.9f), true)
        assertEquals(0.8f, p.nearRight.x, 1e-6f)
        p.move(3, Spot(0.6f, 0.5f), false)
        assertEquals(0.30f, p.farLeft.x, 1e-6f)
    }

    @Test
    fun alarms() {
        val a = Alarms()
        var t = 0L
        fun run(ms: Long, online: Boolean = true, motors: Boolean = true, tracking: Boolean = true, blocked: Boolean = false, lean: Float = 0f): List<Int> {
            val out = ArrayList<Int>()
            repeat((ms / 100).toInt()) {
                t += 100
                a.tick(t, t, Alarms.State(online, motors, tracking, blocked, lean))?.let { out += it.beeps }
            }
            return out
        }
        assertEquals(emptyList<Int>(), run(5000))
        assertEquals(listOf(2, 2, 2), run(7000, blocked = true))       // відразу, за 3 і за 6 секунд
        assertEquals(emptyList<Int>(), run(3000))
        assertEquals(listOf(2), run(1000, lean = -28f))
        assertEquals(emptyList<Int>(), run(1000, tracking = false))    // на мить - ще не біда
        assertEquals(listOf(3), run(2000, tracking = false))
        assertEquals(listOf(4), run(1000, online = false))
        assertTrue(a.needsConfirm)
        assertEquals(emptyList<Int>(), run(1000))                      // зв'язок повернувся
        assertEquals(listOf(5, 5), run(4000, motors = false))
        assertTrue(a.needsConfirm)
        a.confirm()
        assertEquals(emptyList<Int>(), run(9000, motors = false))
        run(1000)
        a.userMotorsOff()                                              // вимкнули самі
        assertEquals(emptyList<Int>(), run(5000, motors = false))
        assertEquals(Alarms.Code.FELL, a.log.first().code)
        // без моторів і без плати мовчимо
        assertEquals(emptyList<Int>(), Alarms().let { b -> (1..50).mapNotNull { b.tick(it * 100L, 0, Alarms.State(false, false, false, false, 40f))?.beeps } })
    }
}
