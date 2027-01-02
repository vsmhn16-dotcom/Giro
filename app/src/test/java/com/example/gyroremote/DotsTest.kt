package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Кімната на телефоні без карти глибини: лише розкидані точки з похибкою. */
class DotsTest {
    private val none = MapFrame(0.0, Vec(0.0, 0.0, 0.0))

    private enum class Kind { FLAT, WALL, ROUND }
    private class Thing(val kind: Kind, val points: List<Vec>)

    /** Стіна з полицями й картинами, шафа, стіл, підлога з килимом і дві круглі речі. */
    private fun room(rnd: Random): List<Thing> {
        fun r(a: Double, b: Double) = a + (b - a) * rnd.nextDouble()
        fun tube(x: Double, z: Double, radius: Double, high: Double, n: Int) = List(n) {
            val t = r(0.0, 2 * PI)
            Vec(x + radius * sin(t), r(0.05, high), z + radius * cos(t))
        }
        return listOf(
            Thing(Kind.WALL, List(900) { Vec(r(0.0, 4.0), r(0.2, 2.0), 0.0) }),
            Thing(Kind.WALL, List(700) { Vec(0.0, r(0.2, 2.0), r(0.0, 3.0)) }),
            // шафа 80 на 50 см: перед і бік
            Thing(Kind.WALL, List(300) { Vec(r(2.6, 3.4), r(0.1, 1.8), 1.0) } + List(200) { Vec(2.6, r(0.1, 1.8), r(0.5, 1.0)) }),
            Thing(Kind.FLAT, List(900) { Vec(r(0.0, 4.0), 0.0, r(0.0, 3.0)) }),
            Thing(Kind.FLAT, List(200) { Vec(r(0.5, 1.5), 0.72, r(1.8, 2.4)) }),
            Thing(Kind.ROUND, tube(2.2, 2.4, 0.16, 0.6, 160)),
            Thing(Kind.ROUND, tube(3.4, 2.3, 0.28, 0.9, 300))
        )
    }

    @Test
    fun kindsFromDots() {
        val rnd = Random(4)
        val things = room(rnd)
        val all = things.flatMap { t -> t.points.map { it to t.kind } }
        val s = Dots()
        val eye = Vec(2.0, 1.2, 1.6)
        val ids = IntArray(all.size) { it }
        repeat(4) { k ->
            val spread = 0.03 - 0.005 * k                    // точки уточнюються з часом
            val xyz = FloatArray(all.size * 3)
            all.forEachIndexed { i, (p, _) ->
                val d = eye - p
                val e = p + d * (rnd.nextGaussian() * spread * 0.8 / max(0.5, d.length))
                xyz[i * 3] = e.x.toFloat()
                xyz[i * 3 + 1] = e.y.toFloat()
                xyz[i * 3 + 2] = e.z.toFloat()
            }
            s.add(ids, xyz, eye, none)
        }
        val ok = HashMap<Kind, IntArray>()
        for (c in s.patches()) {
            val m = c.at
            val kind = if (c.round) Kind.ROUND else if (c.normal.y > 0.8) Kind.FLAT else Kind.WALL
            // що тут насправді, крім місць, де дві речі сходяться
            val near = things.map { t -> t.kind to t.points.minOf { (it - m).length } }.sortedBy { it.second }
            if (near.first { it.first != near[0].first }.second < 0.18) continue
            val n = ok.getOrPut(near[0].first) { IntArray(2) }
            n[1]++
            if (kind == near[0].first) n[0]++
        }
        println("з точок: " + ok.entries.joinToString { "${it.key} ${it.value[0]}/${it.value[1]}" })
        for ((k, n) in ok) assertTrue("$k ${n[0]} з ${n[1]}", n[1] > 30 && n[0] > n[1] * if (k == Kind.ROUND) 0.75 else 0.93)

        // у сітці й у файлі ті самі латки
        val g = Scan()
        repeat(4) { g.addDots(ids, FloatArray(all.size * 3) { i -> all[i / 3].first.let { p -> if (i % 3 == 0) p.x else if (i % 3 == 1) p.y else p.z }.toFloat() }, eye, none) }
        val out = ByteArrayOutputStream()
        g.write(out)
        val t = Scan()
        assertTrue(t.read(ByteArrayInputStream(out.toByteArray())))
        fun kinds(x: Scan) = x.tiles().let { q -> (0 until q.n).groupingBy { q.kindOf(it) }.eachCount() }
        assertEquals(kinds(g), kinds(t))
        assertTrue(kinds(g).keys.containsAll(listOf(Scan.Kind.FLOOR, Scan.Kind.TABLE, Scan.Kind.ROUND, Scan.Kind.WALL)))
    }
}
