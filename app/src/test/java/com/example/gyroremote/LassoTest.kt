package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class LassoTest {
    private val rnd = Random(4)

    /** Веде вздовж шляху з тремтінням, як магніт: сантиметр, інколи перескакує на плінтус. */
    private fun lead(l: Lasso, path: List<Vec>, shake: Double = 0.008): List<Int> {
        val grown = ArrayList<Int>()
        l.begin(path[0])
        var n = 0
        for (i in 1 until path.size) {
            val a = path[i - 1]
            val b = path[i]
            val steps = (a.floorDistance(b) / 0.03).toInt().coerceAtLeast(1)
            for (k in 0 until steps) {
                val p = a + (b - a) * (k.toDouble() / steps)
                val jump = if (rnd.nextInt(14) == 0) 0.07 else 0.0
                val q = p + Vec(rnd.nextGaussian() * shake + jump, 0.0, rnd.nextGaussian() * shake + jump)
                if (l.add(q, jump == 0.0, Vec(1.5, 1.2, 1.0))) grown += n
                n++
            }
        }
        l.end()
        return grown
    }

    /** Кімната 3.2 на 2.4 м з виступом: кути стають на місце, кожен метр випрямляється. */
    @Test
    fun straightWallsAndCorners() {
        for (turn in listOf(0.0, 0.4)) {
            val room = listOf(Vec(0.0, 0.0, 0.0), Vec(3.2, 0.0, 0.0), Vec(3.2, 0.0, 1.0), Vec(2.8, 0.0, 1.0), Vec(2.8, 0.0, 2.4), Vec(0.0, 0.0, 2.4)).map { it.turned(turn) }
            val l = Lasso()
            val grown = lead(l, room)
            val all = l.pieces()
            val straight = all.filter { !it.arc }
            println("ласо: шматків ${all.size}, прямих ${straight.size}, виростало ${grown.size} разів")
            assertEquals(5, all.size)
            assertEquals(5, straight.size)
            val corners = all.map { it.path[0] } + all.last().path[1]
            val worst = corners.indices.maxOf { corners[it].floorDistance(room[it]) }
            println("кути ±${"%.1f".format(worst * 100)} см")
            assertTrue("$worst", worst < 0.035)
            for (i in 1 until all.size) assertTrue(all[i].path[0].floorDistance(all[i - 1].path[1]) < 1e-6)
            // стіна 3.2 м росла по метру, не чекаючи кінця
            assertTrue(grown.size >= 6)
        }
    }

    /** Сто разів з різним тремтінням: зайвих шматків не буває майже ніколи. */
    @Test
    fun manyShakyHands() {
        val room = listOf(Vec(0.0, 0.0, 0.0), Vec(3.2, 0.0, 0.0), Vec(3.2, 0.0, 1.0), Vec(2.7, 0.0, 1.0), Vec(2.7, 0.0, 2.4), Vec(0.0, 0.0, 2.4))
        var right = 0
        var far = 0
        repeat(100) { n ->
            val l = Lasso()
            lead(l, room, 0.005 + 0.007 * n / 100)
            val all = l.pieces()
            if (all.size == 5) right++
            if (all.any { p -> p.path.any { q -> (1 until room.size).minOf { i -> Lasso.away(room[i - 1], room[i], q) } > 0.06 } }) far++
        }
        println("ласо сто разів: без зайвих шматків $right, далі 6 см від стіни $far")
        assertTrue("$right $far", right >= 85 && far <= 3)
    }

    /** Кругла стіна радіусом 0.8 м між двома прямими. */
    @Test
    fun roundWall() {
        val arc = (0..30).map { val a = it / 30.0 * PI / 2; Vec(1.5 + 0.8 * sin(a), 0.0, 0.8 - 0.8 * cos(a)) }
        val path = listOf(Vec(0.0, 0.0, 0.0)) + arc + listOf(Vec(2.3, 0.0, 2.2))
        val l = Lasso()
        lead(l, path, 0.005)
        val all = l.pieces()
        println("кругла стіна: " + all.joinToString { (if (it.arc) "дуга " else "пряма ") + "%.2f".format(it.length) })
        assertTrue(all.any { it.arc } && !all.first().arc)
        // усі точки результату лежать на справжній стіні
        fun off(p: Vec) = (1 until path.size).minOf { i ->
            val d = path[i] - path[i - 1]
            val k = ((p - path[i - 1]).dot(d) / d.dot(d)).coerceIn(0.0, 1.0)
            p.floorDistance(path[i - 1] + d * k)
        }
        val worst = all.flatMap { it.path }.maxOf { off(it) }
        println("дуга ±${"%.1f".format(worst * 100)} см")
        assertTrue("$worst", worst < 0.045)
        for (i in 1 until all.size) assertTrue(all[i].path.first().floorDistance(all[i - 1].path.last()) < 0.06)
    }

    /** Палець відпустили й продовжили звідти ж: лінія та сама. */
    @Test
    fun goesOnAfterLift() {
        val l = Lasso()
        lead(l, listOf(Vec(0.0, 0.0, 0.0), Vec(1.3, 0.0, 0.0)))
        assertEquals(1, l.pieces().size)
        lead(l, listOf(Vec(1.35, 0.0, 0.0), Vec(2.5, 0.0, 0.0)))
        assertEquals(1, l.pieces().size)
        assertEquals(2.5, l.pieces()[0].length, 0.06)
        lead(l, listOf(Vec(0.0, 0.0, 2.0), Vec(1.0, 0.0, 2.0)))
        assertEquals(2, l.pieces().size)
    }

    /** Знімок: дошки підлоги, плінтус, світла стіна. Палець тремтить навколо краю, магніт тримає його. */
    @Test
    fun magnetFindsFloorEdge() {
        val w = 640
        val h = 360
        val slope = 0.2
        fun edge(x: Double) = 180 + slope * (x - 320)
        val g = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val d = y - edge(x.toDouble())
            val v = when {
                d > 0 -> 110 + 10 * sin(d * 0.25) + 6 * sin(x * 0.13 + d)    // дошки
                d > -26 -> 165.0                                             // плінтус
                else -> 205.0
            }
            g[y * w + x] = (v + rnd.nextGaussian() * 5).toInt().coerceIn(0, 255).toByte()
        }
        // палець тремтить на 6 пікселів. Спершу напрямок невідомий, далі магніт знає, куди йде лінія
        for (known in listOf(false, true)) {
            val off = ArrayList<Double>()
            var lost = 0
            repeat(6) {
                val m = Magnet()
                for (i in 0 until 100) {
                    val u = 60.0 + i * 5
                    val hint = if (known) doubleArrayOf(u - 8, edge(u - 8) + rnd.nextGaussian(), kotlin.math.atan(slope) + rnd.nextGaussian() * 0.02) else null
                    val hit = m.pull(g, w, h, u, edge(u) + rnd.nextGaussian() * 6, 30.0, hint)
                    if (hit == null) lost++ else off += abs(hit.v - edge(hit.u)) / hypot(1.0, slope)
                }
            }
            val wrong = off.count { it > 3 } / 6.0
            println("магніт${if (known) ", напрямок відомий" else ""}: не той край $wrong %, решта ±${"%.1f".format(off.filter { it <= 3 }.max())} пікс., не знайшов $lost")
            assertEquals(0, lost)
            assertTrue("$wrong", wrong < if (known) 1.0 else 6.0)
        }
        // на рівному місці нема за що триматись
        assertEquals(null, Magnet().pull(ByteArray(w * h) { 120 }, w, h, 300.0, 200.0, 30.0))
    }

    /** Обвели ласо всю кімнату з одним круглим кутом: стіни рівні, підлога заповнилась. */
    @Test
    fun lassoMakesRoom() {
        val arc = (0..30).map { val a = it / 30.0 * PI / 2; Vec(2.4 + 0.8 * sin(a), 0.0, 0.8 - 0.8 * cos(a)) }
        val path = listOf(Vec(0.0, 0.0, 0.0)) + arc + listOf(Vec(3.2, 0.0, 2.4), Vec(0.0, 0.0, 2.4), Vec(0.0, 0.0, 0.05))
        val l = Lasso()
        lead(l, path, 0.006)
        val lines = l.pieces().flatMap { p -> p.path.zipWithNext { a, b -> Edge(a, b, false, curve = p.arc) } }
        val t = Walls.grow(Scan.Tiles(), lines, 0.05, 0.0, 1.0, 0.0)
        fun area(k: Scan.Kind) = (0 until t.n).filter { t.kindOf(it) == k }.sumOf { (t.half[it] / 0.47).let { h -> h * h } }
        val floor = 3.2 * 2.4 - (1 - PI / 4) * 0.64
        val walls = 2.4 + 0.8 * PI / 2 + 1.6 + 3.2 + 2.4
        println("   " + l.pieces().joinToString { (if (it.arc) "дуга" else "пряма") + " %.2f".format(it.length) })
        println("кімната ласо: ліній ${lines.size}, підлога ${"%.2f".format(area(Scan.Kind.FLOOR))} з ${"%.2f".format(floor)} м², стіни ${"%.2f".format(area(Scan.Kind.WALL))} з ${"%.2f".format(walls)} м²")
        assertTrue(l.pieces().count { it.arc } == 1 && l.pieces().size in 4..6)
        assertEquals(floor, area(Scan.Kind.FLOOR), 0.3)
        assertEquals(walls, area(Scan.Kind.WALL), 0.5)
    }
}
