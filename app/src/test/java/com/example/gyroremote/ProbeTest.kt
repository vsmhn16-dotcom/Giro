package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Мітка-щуп на голій стіні, де глибина нічого не бачить, і поради під час сканування. */
class ProbeTest {
    private val map = MapFrame(0.3, Vec(1.0, 0.0, -2.0))
    private val rnd = Random(3)

    /** Мітка стоїть у точці at світу ARCore; кут щоразу хибить на кілька градусів. */
    private fun sights(f: ProbeFinder, at: Vec, azimuth: Double, from: Long, n: Int, shake: Double = 0.004, flat: Boolean = false): List<Probe> {
        val out = ArrayList<Probe>()
        for (k in 0 until n) {
            fun e(s: Double) = rnd.nextGaussian() * s
            val a = azimuth + e(0.05)
            val n0 = if (flat) Vec(e(0.05), 1.0, e(0.05)) else Vec(sin(a), e(0.05), cos(a))
            val s = MarkerSight(0, at + Vec(e(shake), e(shake), e(shake)), a, flat, 1.1, from + k * 150L, true, n0 * (1 / n0.length))
            f.onSight(s, map)?.let { out += it }
        }
        return out
    }

    @Test
    fun wallBetweenTwoPlaces() {
        val f = ProbeFinder()
        // стіна x = 2, дивиться в бік мінус x; у руці мітка їде - не рахуємо
        assertEquals(0, sights(f, Vec(2.0, 1.0, 0.0), -Math.PI / 2, 0, 20, shake = 0.08).size)
        val first = sights(f, Vec(2.0, 1.0, 0.0), -Math.PI / 2, 10_000, 30)
        assertEquals("одне прикладання - один запис", 1, first.size)
        val second = sights(f, Vec(2.0, 1.1, 2.4), -Math.PI / 2, 20_000, 30)
        assertEquals(1, second.size)
        val table = sights(f, Vec(0.5, 0.72, 1.0), 0.0, 30_000, 30, flat = true)
        assertEquals(1, table.size)
        assertEquals(1.0, table[0].normal.y, 1e-9)

        val s = Scan()
        s.addFaces(listOf(Scan.Face(false, Vec(0.0, 1.0, 0.0), listOf(Vec(-1.0, 0.0, -1.0), Vec(2.0, 0.0, -1.0), Vec(2.0, 0.0, 3.0), Vec(-1.0, 0.0, 3.0)).map { map.toMap(it) })))
        (first + second + table).forEach { s.addProbe(it) }
        fun look(s: Scan) {
            val t = s.tiles()
            var wall = 0
            var worst = 0.0
            var between = 0
            for (i in 0 until t.n) if (t.kindOf(i) == Scan.Kind.WALL) {
                // назад у світ ARCore, де стіна проста
                val p = (t.place(i) - Vec(1.0, 0.0, -2.0)).turned(-0.3)
                wall++
                worst = maxOf(worst, abs(p.x - 2.0))
                if (p.z in 1.0..1.4) between++
            }
            println("щуп: стіна $wall квадратиків, посередині $between, відхилення ${(worst * 100).toInt()} см")
            assertTrue("$wall", wall > 900 && between > 100)
            assertTrue("$worst", worst < 0.06)
            assertTrue((0 until t.n).count { t.kindOf(it) == Scan.Kind.TABLE } > 80)
        }
        look(s)
        val out = ByteArrayOutputStream()
        s.write(out)
        val r = Scan()
        assertTrue(r.read(ByteArrayInputStream(out.toByteArray())))
        look(r)
    }

    @Test
    fun coachTellsWhatIsWrong() {
        fun run(seconds: Int, share: Double = 0.5, far: Double = 1.5, at: (Double) -> Vec, turn: (Double) -> Double): String? {
            val c = ScanCoach()
            var tip: String? = null
            for (k in 0..seconds * 10) {
                val t = k / 10.0
                c.onDepth(share, far)
                tip = c.onPose(at(t), turn(t), k * 100L)
            }
            return tip
        }
        val walk = { t: Double -> Vec(0.3 * t, 1.2, 0.0) }
        assertEquals(null, run(8, at = walk, turn = { 0.2 * sin(it) }))
        assertTrue(run(8, at = walk, turn = { it * 1.5 })!!.contains("повільніше"))
        assertTrue(run(8, at = { Vec(0.0, 1.2, 0.0) }, turn = { it * 0.5 })!!.contains("Не крутись"))
        assertTrue(run(8, at = { Vec(0.0, 1.2, 0.0) }, turn = { 0.0 })!!.contains("убік"))
        assertTrue(run(8, share = 0.03, at = walk, turn = { 0.0 })!!.contains("щуп"))
        assertTrue(run(8, far = 3.3, at = walk, turn = { 0.0 })!!.contains("ближче"))
        assertNotNull(run(8, far = 0.3, at = walk, turn = { 0.0 }))
    }
}
