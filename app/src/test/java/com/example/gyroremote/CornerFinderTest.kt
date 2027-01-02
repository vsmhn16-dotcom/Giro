package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.Random
import kotlin.math.abs

/** Малюємо кут кімнати з плямистими стінами, фотографуємо його й шукаємо камеру з іншого боку. */
class CornerFinderTest {
    init {
        nu.pattern.OpenCV.loadLocally()
    }

    private val g = Glass(800, 600, 620.0, 620.0, 400.0, 300.0)
    private val rnd = Random(3)

    /** Плями різного розміру: 2 м на 2 м, сантиметр на клітинку. */
    private val paint = List(3) {
        val n = 200
        val a = FloatArray(n * n) { 128f }
        for (size in intArrayOf(40, 16, 6, 3)) for (k in 0 until 40_000 / (size * size)) {
            val x = rnd.nextInt(n)
            val z = rnd.nextInt(n)
            val add = (rnd.nextGaussian() * 30).toFloat()
            for (i in 0 until size) for (j in 0 until size) a[(z + i) % n * n + (x + j) % n] += add
        }
        a
    }

    private fun cross(a: Vec, b: Vec) = Vec(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)

    private fun seat(eye: Vec, look: Vec): Seat {
        val f = (look - eye).let { it * (1 / it.length) }
        val r = cross(f, Vec(0.0, 1.0, 0.0)).let { it * (1 / it.length) }
        return Seat(eye, r, cross(f, r), f)
    }

    private fun draw(s: Seat): Mat {
        val out = ByteArray(g.w * g.h)
        for (v in 0 until g.h) for (u in 0 until g.w) {
            val r = s.ray((u - g.cx) / g.fx, (v - g.cy) / g.fy)
            val ks = listOf(-s.eye.y / r.y, -s.eye.x / r.x, -s.eye.z / r.z)
            val side = ks.indices.filter { ks[it] > 0 }.minByOrNull { ks[it] } ?: continue
            val p = s.eye + r * ks[side]
            val (a, b) = listOf(p.x to p.z, p.z to p.y, p.x to p.y)[side]
            val i = Math.floorMod((a * 100).toInt(), 200)
            val j = Math.floorMod((b * 100).toInt(), 200)
            out[v * g.w + u] = (paint[side][j * 200 + i] + rnd.nextGaussian() * 3).toInt().coerceIn(0, 255).toByte()
        }
        return Mat(g.h, g.w, CvType.CV_8UC1).also { it.put(0, 0, out) }
    }

    private fun pixel(s: Seat, p: Vec): List<Double> {
        val d = p - s.eye
        val z = d.dot(s.ahead)
        return listOf(d.dot(s.right) / z * g.fx + g.cx, d.dot(s.down) / z * g.fy + g.cy)
    }

    @Test
    fun findsCameraByPhoto() {
        val from = seat(Vec(1.8, 1.2, 1.6), Vec(0.1, 0.4, 0.1))
        val marks = listOf(Vec(0.0, 0.0, 0.0), Vec(0.0, 0.8, 0.0), Vec(0.0, 0.0, 0.8), Vec(0.8, 0.0, 0.0)).flatMap { pixel(from, it) }.toDoubleArray()
        val m = CornerPhoto.read(from, g, marks, 0.0)
        assertEquals(null, m.error)
        val finder = CornerFinder()
        assertTrue(finder.add(CornerPhoto("Кут 1", "", 0, g, from, marks, m.corner, m.left, m.right, null), draw(from)))
        assertEquals(1, finder.ready)
        for ((eye, look) in listOf(Vec(1.5, 1.1, 1.9) to Vec(0.2, 0.3, 0.0), Vec(2.2, 1.3, 1.3) to Vec(0.0, 0.5, 0.2), Vec(1.3, 1.2, 1.2) to Vec(0.0, 0.4, 0.0))) {
            val real = seat(eye, look)
            val world = real.moved(-0.8, Vec(1.0, 0.0, 2.0))          // світ ARCore повернутий
            val s = finder.find(draw(real), g, world, eye.y, MapFrame(0.0, Vec(0.0, 0.0, 0.0)), false) { true }
            assertNotNull("не впізнав з $eye", s)
            val off = s!!.place.of(world.eye).floorDistance(eye)
            println("фото кута: ${s.fix.hits} деталей, похибка %.1f см".format(off * 100))
            assertTrue("$off", off < 0.03)
            assertTrue(abs(wrapAngle(s.place.turn - 0.8)) < 0.01)
        }
        // інша кімната з тими самими розмірами, але іншими плямами
        val other = CornerFinderTest()
        for (p in other.paint) p.reverse()
        assertEquals(null, finder.find(other.draw(seat(Vec(1.5, 1.1, 1.9), Vec(0.2, 0.3, 0.0))), g, from, Double.NaN, MapFrame(0.0, Vec(0.0, 0.0, 0.0)), false) { true })
    }
}
