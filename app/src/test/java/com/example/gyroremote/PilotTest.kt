package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Робот, що слухається із запізненням, як справжній: команда доходить за 0,3 с, швидкість наростає за секунду. */
class PilotTest {
    private class Robot(val rnd: Random, val forward: Int, val left: Int) {
        var x = 0.0
        var z = 0.0
        var h = rnd.nextDouble() * 6 - 3
        var v = 0.0
        var w = 0.0
        val late = ArrayDeque<Pilot.Order>()
        val lag = 0.5 + rnd.nextDouble() * 0.8
        val slip = rnd.nextGaussian() * 0.015          // трохи котиться сам
        fun step(o: Pilot.Order) {
            late.addLast(o)
            val c = if (late.size > 3) late.removeFirst() else Pilot.Order(0, 0)
            repeat(10) {
                v += (c.speed / 100.0 * forward - v) * 0.01 / lag
                w += (c.spin / 100.0 * left * 4 - w) * 0.01 / 0.4       // колія 50 см
                h += w * 0.01
                x += (v + slip) * sin(h) * 0.01
                z += (v + slip) * cos(h) * 0.01
            }
        }
    }

    private fun run(p: Pilot, r: Robot, from: Long, blind: Boolean = false): Long {
        var t = from
        while (p.active && t - from < 120_000) {
            t += 100
            if (!blind || t - from < 6000) {
                p.onPose(Vec(r.x + r.rnd.nextGaussian() * 0.01, 1.0, r.z + r.rnd.nextGaussian() * 0.01), wrapAngle(r.h + r.rnd.nextGaussian() * 0.01), t)
            }
            r.step(p.step(t))
        }
        assertTrue("не зупинився", !p.active)
        repeat(30) { t += 100; r.step(p.step(t)) }
        return t
    }

    @Test
    fun learnsAndArrives() {
        val rnd = Random(3)
        var worst = 0.0
        var sum = 0.0
        for (n in 0 until 300) {
            val r = Robot(rnd, if (rnd.nextBoolean()) 1 else -1, if (rnd.nextBoolean()) 1 else -1)
            val p = Pilot()
            p.onPose(Vec(0.0, 1.0, 0.0), r.h, 0)
            p.learn(0)
            var t = run(p, r, 0)
            assertEquals(p.message, r.forward, p.forwardSign)
            assertEquals(p.message, r.left, p.leftSign)
            assertTrue("під час вивчення від'їхав на ${hypot(r.x, r.z)}", hypot(r.x, r.z) < 1.1)
            for (k in 0..2) {
                val a = rnd.nextDouble() * 2 * PI
                val g = Vec(r.x + sin(a) * (0.5 + k * 1.5), 1.0, r.z + cos(a) * (0.5 + k * 1.5))
                p.driveTo(g, t)
                t = run(p, r, t)
                assertTrue("заїзд $n/$k: ${p.message}", p.arrived)
                worst = maxOf(worst, hypot(r.x - g.x, r.z - g.z))
                sum += hypot(r.x - g.x, r.z - g.z)
            }
        }
        println("промах: у середньому ${(sum / 9).toInt()} см, найгірше ${(worst * 100).toInt()} см")
        assertTrue("промах $worst м", worst < 0.60)
    }

    @Test
    fun stopsWhenBlindOrWrong() {
        val r = Robot(Random(1), 1, 1)
        val p = Pilot().apply { forwardSign = 1; leftSign = 1 }
        p.onPose(Vec(0.0, 1.0, 0.0), r.h, 0)
        p.driveTo(Vec(sin(r.h) * 5, 1.0, cos(r.h) * 5), 0)
        run(p, r, 0, blind = true)                       // камера згасла посеред дороги
        assertTrue(p.message, p.message.contains("камера") && !p.arrived)
        assertTrue(hypot(r.x, r.z) < 2.0)

        val back = Robot(Random(2), -1, 1)               // знак переплутаний: їде геть від точки
        val q = Pilot().apply { forwardSign = 1; leftSign = 1 }
        q.onPose(Vec(0.0, 1.0, 0.0), back.h, 0)
        q.driveTo(Vec(sin(back.h) * 2, 1.0, cos(back.h) * 2), 0)
        run(q, back, 0)
        assertTrue(q.message, q.message.contains("віддаляюсь"))
        assertTrue(hypot(back.x, back.z) < 1.2)
    }
}
