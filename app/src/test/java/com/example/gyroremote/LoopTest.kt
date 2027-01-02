package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Периметр в обидва боки і СТОП у будь-яку мить. */
class LoopTest {
    private val room = listOf(Vec(0.0, 0.0, 0.0), Vec(3.0, 0.0, 0.0), Vec(3.2, 0.0, 4.0), Vec(-0.3, 0.0, 3.8))

    private class Robot(val rnd: Random, var x: Double, var z: Double, var h: Double) {
        var v = 0.0
        var w = 0.0
        val late = ArrayDeque<Pilot.Order>()
        val lag = 0.5 + rnd.nextDouble() * 0.8
        fun step(o: Pilot.Order) {
            late.addLast(o)
            val c = if (late.size > 3) late.removeFirst() else Pilot.Order(0, 0)
            repeat(10) {
                v += (c.speed / 100.0 - v) * 0.01 / lag
                w += (c.spin / 100.0 * 4 - w) * 0.01 / 0.4
                h += w * 0.01
                x += v * sin(h) * 0.01
                z += v * cos(h) * 0.01
            }
        }
        fun see() = Vec(x + rnd.nextGaussian() * 0.01, 1.0, z + rnd.nextGaussian() * 0.01)
    }

    private fun pilot() = Pilot().apply { forwardSign = 1; leftSign = 1 }

    @Test
    fun clockwiseIsClockwise() {
        // на карті зверху X праворуч, Z вниз: праворуч, потім вниз - це за годинником
        assertTrue(Loop.area(listOf(Vec(0.0, 0.0, 0.0), Vec(1.0, 0.0, 0.0), Vec(1.0, 0.0, 1.0))) > 0)
        assertTrue(Loop.area(Loop.of(room, true)!!.points) > 0)
        assertTrue(Loop.area(Loop.of(room.reversed(), true)!!.points) > 0)
        assertTrue(Loop.area(Loop.of(room, false)!!.points) < 0)
        assertTrue(Loop.of(room.take(2), true) == null)
        assertTrue(Loop.crosses(listOf(room[0], room[2], room[1], room[3])))
        assertTrue(!Loop.crosses(room))
    }

    @Test
    fun simplifyKeepsCorners() {
        val drawn = (0..20).map { Vec(it * 0.1, 0.0, 0.0) } + (1..20).map { Vec(2.0, 0.0, it * 0.1) }
        val s = Loop.simplify(drawn)
        assertEquals("лишилось ${s.size}", 3, s.size)
        assertTrue(s[1].floorDistance(Vec(2.0, 0.0, 0.0)) < 0.01)
    }

    @Test
    fun drivesAroundBothWays() {
        val rnd = Random(4)
        var worst = 0.0
        var sum = 0.0
        var n = 0
        for (k in 0 until 120) {
            val clockwise = k % 2 == 0
            val loop = Loop.of(room, clockwise)!!
            val r = Robot(rnd, rnd.nextDouble() * 3, rnd.nextDouble() * 3, rnd.nextDouble() * 6)
            val p = pilot()
            var t = 0L
            p.onPose(r.see(), r.h, t)
            p.follow(loop, 2, t)
            var turned = 0.0
            var joined = false
            while (p.active && t < 400_000) {
                t += 100
                p.onPose(r.see(), wrapAngle(r.h + rnd.nextGaussian() * 0.01), t)
                val before = r.h
                r.step(p.step(t))
                val off = loop.at(loop.nearest(Vec(r.x, 0.0, r.z), 0.0, loop.length)).floorDistance(Vec(r.x, 0.0, r.z))
                if (off < 0.1) joined = true
                if (joined) {
                    turned += r.h - before
                    worst = maxOf(worst, off)
                    sum += off
                    n++
                }
            }
            assertTrue("заїзд $k: ${p.message}", p.arrived)
            // за годинником - це весь час праворуч, тобто кут меншає
            assertTrue("крутнувся на $turned", if (clockwise) turned < -9 else turned > 9)
        }
        println("від лінії: у середньому ${(sum / n * 100).toInt()} см, найбільше ${(worst * 100).toInt()} см")
        assertTrue("від лінії $worst", worst < 0.45)
    }

    @Test
    fun turnsAndBacksUp() {
        val rnd = Random(8)
        for (k in 0 until 60) {
            val r = Robot(rnd, 0.0, 0.0, 1.0)
            val p = pilot()
            p.onPose(r.see(), r.h, 0)
            val angle = listOf(Math.PI / 2, -Math.PI / 2, Math.PI)[k % 3]
            p.turnBy(angle, 0)
            var t = 0L
            while (p.active) { t += 100; p.onPose(r.see(), wrapAngle(r.h), t); r.step(p.step(t)) }
            assertTrue(p.message, p.arrived)
            assertTrue("повернув ${r.h - 1}", abs(wrapAngle(r.h - 1 - angle)) < 0.3)
            val x = r.x; val z = r.z; val h = r.h
            p.back(1.0, t)
            while (p.active) { t += 100; p.onPose(r.see(), wrapAngle(r.h), t); r.step(p.step(t)) }
            assertTrue(p.message, p.arrived)
            val back = -((r.x - x) * sin(h) + (r.z - z) * cos(h))
            assertTrue("назад $back", back > 0.7 && back < 1.3)
        }
    }

    @Test
    fun waitsForObstacle() {
        val r = Robot(Random(1), 0.0, 0.0, 0.0)
        val p = pilot()
        p.onPose(r.see(), r.h, 0)
        p.driveTo(Vec(0.0, 1.0, 4.0), 0)
        var t = 0L
        fun go(ms: Int) = repeat(ms / 100) { t += 100; p.onPose(r.see(), wrapAngle(r.h), t); r.step(p.step(t)) }
        go(8000)
        p.clearance = 0.0
        go(5000)
        assertTrue("має чекати", p.active && p.blocked && abs(r.v) < 0.02)
        p.clearance = 1.0
        go(60_000)
        assertTrue(p.message, p.arrived)
        p.onPose(r.see(), r.h, t)
        p.driveTo(Vec(0.0, 1.0, 0.0), t)
        p.clearance = 0.0
        go(60_000)
        assertTrue(p.message, !p.active && !p.arrived && p.message.contains("перешкода"))
    }

    /** Натискаємо СТОП у кожному режимі й у різні миті: команда стає нульовою одразу і назавжди. */
    @Test
    fun stopAlwaysStops() {
        val loop = Loop.of(room, true)!!
        val starts: List<(Pilot) -> Unit> = listOf(
            { it.driveTo(Vec(0.0, 1.0, 4.0), 0) }, { it.follow(loop, 0, 0) }, { it.learn(0) },
            { it.turnBy(2.0, 0) }, { it.back(2.0, 0) }
        )
        for (start in starts) for (at in listOf(0L, 500L, 2900L, 3100L, 4000L, 6000L, 9000L)) for (presses in 1..4) {
            val r = Robot(Random(at), 1.0, 1.0, 0.3)
            val p = pilot()
            val d = Driver(p)
            p.onPose(r.see(), r.h, 0)
            d.start { start(p) }
            var t = 0L
            while (t < at) { t += 100; p.onPose(r.see(), wrapAngle(r.h), t); d.tick(t, true, true, null)?.let { r.step(it) } }
            repeat(presses) {
                val o = d.stop("Зупинено")
                assertEquals(0, o.speed); assertEquals(0, o.spin)
            }
            assertTrue("автопілот не має відпускати робота", d.holding && !p.active)
            repeat(50) {
                t += 100
                p.onPose(r.see(), wrapAngle(r.h), t)
                val o = d.tick(t, true, true, null)!!
                assertEquals(0, o.speed); assertEquals(0, o.spin)
                r.step(o)
            }
            assertTrue("ще котиться ${r.v}", hypot(r.v, r.w) < 0.02)
            d.release()
            assertTrue(d.tick(t, true, true, null) == null)
        }
        // зв'язок зник або мотори вимкнулись: нічого не шлемо, само не продовжується
        val p = pilot(); val d = Driver(p)
        p.onPose(Vec(0.0, 1.0, 0.0), 0.0, 0)
        d.start { p.driveTo(Vec(0.0, 1.0, 4.0), 0) }
        assertTrue(d.tick(100, false, true, null) == null && !p.active && p.message.contains("зв'язок"))
        d.start { p.driveTo(Vec(0.0, 1.0, 4.0), 0) }
        assertTrue(d.tick(100, true, false, null) == null && !p.active && !d.holding)
    }

    /** Точки ставлять у будь-якому порядку - периметр усе одно виходить без перехресть. */
    @Test
    fun pointsInAnyOrder() {
        val rnd = java.util.Random(5)
        repeat(200) {
            val p = ArrayList<Vec>()
            repeat(4 + rnd.nextInt(9)) {
                val q = Vec(rnd.nextDouble() * 5, 0.0, rnd.nextDouble() * 3)
                p.add(Loop.place(p, q), q)
                val u = Loop.untangle(p)
                assertEquals(p.toSet(), u.toSet())
                p.clear()
                p += u
                assertTrue("перетин", p.size < 4 || !Loop.crosses(p))
            }
        }
        // новий кут посеред сторони стає між її кінцями
        val box = listOf(Vec(0.0, 0.0, 0.0), Vec(4.0, 0.0, 0.0), Vec(4.0, 0.0, 3.0), Vec(0.0, 0.0, 3.0))
        assertEquals(2, Loop.place(box, Vec(4.2, 0.0, 1.5)))
        assertEquals(4, Loop.place(box, Vec(0.1, 0.0, 1.0)))
    }

    /** Периметр сам обходить кімнату, стіл і тумбу не зачіпає. */
    @Test
    fun outlineKeepsDistance() {
        val made = ScanTest()
        val s = Scan()
        made.scan(s, 0, 300, false)
        val m = s.mesh()
        val line = Outline.of(s.tiles(), m.edges, m.floorY!!, 0.4)!!
        val loop = Loop.of(line, true)!!
        println("сам склав периметр: ${line.size} кутів, %.1f м".format(loop.length))
        assertTrue(line.size in 4..16 && loop.length > 4)
        for (k in 0..100) {
            val p = made.room(loop.at(loop.length * k / 100))
            assertTrue("$p", p.x in 0.3..3.7 && p.z in 0.3..2.7)
            // найкоротша відстань до стільниці
            val dx = maxOf(0.8 - p.x, 0.0, p.x - 1.8)
            val dz = maxOf(1.7 - p.z, 0.0, p.z - 2.4)
            assertTrue("стіл $p", kotlin.math.hypot(dx, dz) > 0.3)
            assertTrue("ваза $p", kotlin.math.hypot(p.x - 3.0, p.z - 2.0) > 0.45)
        }
    }
}
