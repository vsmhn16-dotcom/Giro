package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs

/** Кут кімнати (0, 0, 0): ліва стіна вздовж Z, права - вздовж X. Камера дивиться в кут. */
class CornerTest {
    private val g = Glass(1280, 960, 1000.0, 1000.0, 640.0, 480.0)
    private val left = Vec(0.0, 0.0, 1.0)
    private val right = Vec(1.0, 0.0, 0.0)

    private fun cross(a: Vec, b: Vec) = Vec(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)
    private fun seat(eye: Vec, look: Vec): Seat {
        val f = (look - eye).let { it * (1 / it.length) }
        val r = cross(f, Vec(0.0, 1.0, 0.0)).let { it * (1 / it.length) }
        return Seat(eye, r, cross(f, r), f)
    }

    private fun pixel(s: Seat, p: Vec): Pair<Double, Double> {
        val d = p - s.eye
        val z = d.dot(s.ahead)
        return d.dot(s.right) / z * g.fx + g.cx to d.dot(s.down) / z * g.fy + g.cy
    }

    private fun photo(s: Seat): CornerPhoto {
        val marks = listOf(Vec(0.0, 0.0, 0.0), Vec(0.0, 1.0, 0.0), left * 1.0, right * 1.2).flatMap { pixel(s, it).toList() }.toDoubleArray()
        val m = CornerPhoto.read(s, g, marks, 0.0)
        assertEquals(null, m.error)
        return CornerPhoto("Кут", "", 90, g, s, marks, m.corner, m.left, m.right, null)
    }

    @Test
    fun marksGiveCorner() {
        val s = seat(Vec(2.2, 1.2, 1.9), Vec(0.2, 0.3, 0.2))
        val c = photo(s)
        assertTrue(c.corner.length < 1e-6)
        assertTrue((c.left - left).length < 1e-6 && (c.right - right).length < 1e-6)
        // пікселі підлоги й обох стін повертаються на свої місця
        for (p in listOf(Vec(0.5, 0.0, 0.6), Vec(0.0, 0.5, 0.7), Vec(0.8, 0.4, 0.0))) assertTrue((c.place(pixel(s, p).first, pixel(s, p).second)!! - p).length < 1e-6)
        // помилки в лініях пояснюємо
        val marks = c.marks.copyOf()
        marks[2] += 250.0
        assertTrue(CornerPhoto.read(s, g, marks, 0.0).error!!.contains("Рожева"))
        marks[1] = 10.0
        assertNotNull(CornerPhoto.read(s, g, marks, 0.0).error)
    }

    /** Кут уже намальовано на карті, але карта з'їхала на 11 см і 3 градуси. */
    @Test
    fun findsCornerOnMap() {
        val a = 0.05
        val shift = Vec(0.10, 0.0, -0.05)
        fun m(p: Vec) = p.turned(a) + shift
        val edges = listOf(
            Edge(m(Vec(0.0, 0.0, 2.0)), m(Vec(0.0, 0.0, 0.1)), false), Edge(m(Vec(0.05, 0.0, 0.0)), m(Vec(1.5, 0.0, 0.0)), false),
            Edge(m(Vec(0.0, 0.0, 2.4)), m(Vec(1.0, 0.0, 2.4)), false), Edge(m(Vec(0.0, 0.0, 0.0)), m(Vec(0.0, 2.0, 0.0)), true)
        )
        val k = CornerPhoto.known(edges, Vec(0.0, 0.0, 0.0), left, right)!!
        assertEquals(a, k.turn, 1e-6)
        assertTrue(k.corner.floorDistance(shift) < 1e-6)
        assertEquals(2, k.lines.size)
        assertEquals(null, CornerPhoto.known(edges, Vec(0.0, 0.0, 0.0), left * -1.0, right))
    }

    @Test
    fun flips() {
        for (d in listOf(0, 90, 180, 270)) {
            val f = Flip(1280, 960, d)
            val (x, y) = f.show(100.0, 700.0)
            assertTrue(x in 0.0..f.wide.toDouble() && y in 0.0..f.tall.toDouble())
            val (u, v) = f.back(x, y)
            assertTrue(abs(u - 100) < 1e-9 && abs(v - 700) < 1e-9)
        }
    }

    /** Інший бік, третина хибних збігів, частина деталей насправді на меблях перед стіною. */
    @Test
    fun cameraPlaceFromPhoto() {
        val rnd = Random(5)
        val c = photo(seat(Vec(2.2, 1.2, 1.9), Vec(0.2, 0.3, 0.2)))
        var worst = 0.0
        var turned = 0.0
        var lost = 0
        repeat(200) {
            val turn = rnd.nextDouble() * 2 * PI - PI
            val shift = Vec(rnd.nextDouble() * 4, -1.0, rnd.nextDouble() * 4)
            val s = seat(Vec(1.2 + rnd.nextDouble() * 1.8, 1.1 + rnd.nextDouble() * 0.3, 1.2 + rnd.nextDouble() * 1.8), Vec(0.3 * rnd.nextDouble(), 0.5, 0.3 * rnd.nextDouble()))
            // світ ARCore відносно карти як завгодно
            val w = s.moved(-turn, (shift * -1.0).turned(-turn))
            val rays = ArrayList<Vec>()
            val points = ArrayList<Vec>()
            for (i in 0 until 90) {
                val real = when (rnd.nextInt(3)) {
                    0 -> Vec(rnd.nextDouble() * 1.5, 0.0, rnd.nextDouble() * 1.5)
                    1 -> Vec(0.0, rnd.nextDouble() * 1.5, rnd.nextDouble() * 1.5)
                    else -> Vec(rnd.nextDouble() * 1.5, rnd.nextDouble() * 1.5, 0.0)
                }
                val (u, v) = pixel(c.seat, real)
                val p = c.place(u, v) ?: continue
                // справжня річ інколи ближча, ніж стіна, на яку її помилково поставило фото
                val thing = if (i % 6 == 0) c.seat.eye + (real - c.seat.eye) * 0.8 else real
                val (x, y) = if (i % 3 == 1) rnd.nextDouble() * 1280 to rnd.nextDouble() * 960 else pixel(s, thing)
                rays += w.ray((x + rnd.nextGaussian() - g.cx) / g.fx, (y + rnd.nextGaussian() - g.cy) / g.fy)
                points += p
            }
            val f = PhotoFix.solve(rays, points, rnd)
            if (f == null || f.hits < 20) lost++ else {
                worst = maxOf(worst, (f.eye - s.eye).length)
                turned = maxOf(turned, abs(wrapAngle(f.turn - turn)))
            }
        }
        println("за фото кута: місце ±%.1f см, поворот ±%.2f градуса, не впізнав $lost з 200".format(worst * 100, Math.toDegrees(turned)))
        assertTrue("$worst $turned", worst < 0.06 && turned < 0.02)
        assertTrue("$lost", lost < 10)
        // випадковий набір не стає місцем
        var fooled = 0
        repeat(50) {
            val rays = List(200) { c.seat.ray(rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5) }
            val points = List(200) { Vec(rnd.nextDouble() * 1.5, rnd.nextDouble() * 1.5, if (it % 2 == 0) 0.0 else rnd.nextDouble()) }
            if ((PhotoFix.solve(rays, points, rnd)?.hits ?: 0) >= 20) fooled++
        }
        assertEquals(0, fooled)
    }


    /** Ріг шафи: боки 60 і 100 см, висота 80. Камера зовні, білі лінії йдуть від нас. */
    @Test
    fun outerCorner() {
        val s = seat(Vec(-1.7, 1.25, -1.4), Vec(0.2, 0.4, 0.2))
        val l = left * 0.6
        val r = right * 1.0
        val marks = listOf(Vec(0.0, 0.0, 0.0), Vec(0.0, 0.8, 0.0), l, r).flatMap { pixel(s, it).toList() }.toDoubleArray()
        val m = CornerPhoto.read(s, g, marks, 0.0)
        assertEquals(null, m.error)
        val c = CornerPhoto("Кут", "", 90, g, s, marks, m.corner, m.left, m.right, null)
        assertTrue(c.outer)
        assertTrue(!photo(seat(Vec(2.2, 1.2, 1.9), Vec(0.2, 0.3, 0.2))).outer)
        fun back(p: Vec) = pixel(s, p).let { (u, v) -> c.place(u, v) }
        for (p in listOf(Vec(0.0, 0.5, 0.4), Vec(0.7, 0.3, 0.0), Vec(-0.4, 0.0, 0.3), Vec(0.5, 0.0, -0.4))) assertTrue("$p", (back(p)!! - p).length < 1e-6)
        // вище за шафу і за її краєм - уже не шафа
        assertTrue(back(Vec(0.5, 1.1, 0.0)).let { it == null || (it - Vec(0.5, 1.1, 0.0)).length > 0.2 })
        assertTrue(back(Vec(1.4, 0.3, 0.0)).let { it == null || abs(it.y) < 1e-6 })
        // місце камери за таким кутом
        val rnd = Random(8)
        val other = seat(Vec(-1.3, 1.15, -1.9), Vec(0.3, 0.3, 0.1))
        val w = other.moved(-0.7, Vec(1.0, 0.2, -2.0))
        val rays = ArrayList<Vec>()
        val points = ArrayList<Vec>()
        for (i in 0 until 80) {
            val p = when (i % 3) {
                0 -> Vec(0.0, rnd.nextDouble() * 0.8, rnd.nextDouble() * 0.6)
                1 -> Vec(rnd.nextDouble(), rnd.nextDouble() * 0.8, 0.0)
                else -> Vec(-rnd.nextDouble(), 0.0, rnd.nextDouble() - 0.5)
            }
            points += back(p) ?: continue
            val (u, v) = pixel(other, p)
            rays += w.ray((u + rnd.nextGaussian() - g.cx) / g.fx, (v + rnd.nextGaussian() - g.cy) / g.fy)
        }
        val f = PhotoFix.solve(rays, points, rnd)!!
        println("за зовнішнім кутом: похибка %.1f см".format((f.eye - other.eye).length * 100))
        assertTrue((f.eye - other.eye).length < 0.03 && abs(wrapAngle(f.turn - 0.7)) < 0.01)
    }
}
