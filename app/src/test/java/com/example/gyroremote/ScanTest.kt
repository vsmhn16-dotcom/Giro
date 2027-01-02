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
import kotlin.math.sin
import kotlin.math.sqrt

/** Обходимо вигадану кімнату з камерою глибини й перевіряємо кольори сітки. */
class ScanTest {
    private val w = 160
    private val h = 90
    private val f = 118.0
    private val tilt = 0.5                                    // кімната повернута відносно карти

    // кімната 4 на 3 м; у ній стіл і кругла ваза
    private val vase = Vec(3.0, 0.0, 2.2)
    private val radius = 0.22

    private fun room(p: Vec) = p.turned(-tilt)
    private fun map(p: Vec) = p.turned(tilt)

    /** Відстань уздовж променя до найближчого предмета; промінь у координатах кімнати. */
    private fun ray(o: Vec, d: Vec): Double {
        var best = 99.0
        fun hit(t: Double, ok: (Vec) -> Boolean) {
            if (t > 0.05 && t < best && ok(o + d * t)) best = t
        }
        if (d.y < 0) hit(-o.y / d.y) { true }
        if (d.y < 0) hit((0.7 - o.y) / d.y) { it.x in 0.8..1.8 && it.z in 1.9..2.6 }               // стіл
        hit((0.0 - o.x) / d.x) { true }
        hit((4.0 - o.x) / d.x) { true }
        hit((0.0 - o.z) / d.z) { true }
        hit((3.0 - o.z) / d.z) { true }
        val a = d.x * d.x + d.z * d.z
        val b = (o.x - vase.x) * d.x + (o.z - vase.z) * d.z
        val c = (o.x - vase.x) * (o.x - vase.x) + (o.z - vase.z) * (o.z - vase.z) - radius * radius
        val q = b * b - a * c
        if (q > 0) hit((-b - sqrt(q)) / a) { it.y < 0.8 }
        return best
    }

    private fun scan(): Scan {
        val s = Scan()
        val rnd = Random(6)
        for (k in 0 until 260) {
            val t = k * 0.049
            val eye = Vec(2.0 + 0.9 * cos(t), 1.2, 1.4 + 0.6 * sin(t))
            val yaw = k * 0.37
            val down = 0.25 + 0.3 * sin(k * 0.9)
            // осі камери ARCore у кімнаті: X праворуч, Y угору, Z назад
            val fwd = Vec(sin(yaw) * cos(down), -sin(down), cos(yaw) * cos(down))
            val right = Vec(-cos(yaw), 0.0, sin(yaw))
            val up = Vec(right.y * fwd.z - right.z * fwd.y, right.z * fwd.x - right.x * fwd.z, right.x * fwd.y - right.y * fwd.x)
            val m = listOf(right, up, fwd * -1.0).map { map(it) }
            val e = map(eye)
            val pose = CameraPose(
                floatArrayOf(
                    m[0].x.toFloat(), m[0].y.toFloat(), m[0].z.toFloat(), 0f, m[1].x.toFloat(), m[1].y.toFloat(), m[1].z.toFloat(), 0f,
                    m[2].x.toFloat(), m[2].y.toFloat(), m[2].z.toFloat(), 0f, e.x.toFloat(), e.y.toFloat(), e.z.toFloat(), 1f
                )
            )
            val depth = ShortArray(w * h)
            for (v in 0 until h) for (u in 0 until w) {
                val d = room(pose.direction(Vec((u - 80) / f, (v - 45) / f, 1.0)))
                val z = ray(eye, d)
                depth[v * w + u] = if (z > 8) 0 else (z * 1000 * (1 + rnd.nextGaussian() * 0.004)).toInt().toShort()
            }
            s.addDepth(w, h, depth, null, f, f, 80.0, 45.0, pose, MapFrame(0.0, Vec(0.0, 0.0, 0.0)))
        }
        return s
    }

    private fun check(s: Scan, title: String) {
        var floor = 0; var floorOk = 0; var wall = 0; var wallOk = 0; var round = 0; var roundOk = 0; var table = 0; var tableOk = 0
        for (c in s.solid()) {
            val p = room(c.middle)
            val toVase = hypot(p.x - vase.x, p.z - vase.z)
            when {
                p.y < 0.06 && toVase > 0.5 && p.x in 0.3..3.7 && p.z in 0.3..2.7 -> { floor++; if (c.kind == Scan.Kind.FLAT) floorOk++ }
                abs(p.y - 0.7) < 0.06 && p.x in 0.95..1.65 && p.z in 2.05..2.45 -> { table++; if (c.kind == Scan.Kind.FLAT) tableOk++ }
                toVase < 0.3 && p.y in 0.2..0.7 -> { round++; if (c.kind == Scan.Kind.ROUND) roundOk++ }
                (p.x < 0.08 || p.x > 3.92 || p.z < 0.08) && p.y in 0.3..1.6 && p.x !in 0.1..0.4 -> { wall++; if (c.kind == Scan.Kind.WALL) wallOk++ }
            }
        }
        println("$title: підлога $floorOk/$floor, стіл $tableOk/$table, стіни $wallOk/$wall, кругле $roundOk/$round")
        assertTrue("підлога", floor > 200 && floorOk > floor * 0.97)
        assertTrue("стіл", table > 10 && tableOk > table * 0.9)
        assertTrue("стіни", wall > 200 && wallOk > wall * 0.95)
        assertTrue("кругле", round > 10 && roundOk > round * 0.8)
    }

    @Test
    fun coloursAreRight() {
        val s = scan()
        check(s, "скан")
        // файл зберігає те саме
        val out = ByteArrayOutputStream()
        s.write(out)
        val t = Scan()
        assertTrue(t.read(ByteArrayInputStream(out.toByteArray())))
        assertEquals(s.solid().size, t.solid().size)
        check(t, "з файлу (${out.size() / 1024} КБ)")
        assertTrue(!Scan().read(ByteArrayInputStream(byteArrayOf(1, 2, 3))))
        val m = s.mesh()
        assertTrue(m.lines.values.sumOf { it.size } > 10_000 && m.radius in 2.0..4.0)
    }

    @Test
    fun facesMergeAndHideCells() {
        val s = Scan()
        fun flat(x0: Double, x1: Double, y: Double) = Scan.Face(
            Scan.Kind.FLAT, Vec(0.0, 1.0, 0.0), listOf(Vec(x0, y, 0.0), Vec(x1, y, 0.0), Vec(x1, y, 2.0), Vec(x0, y, 2.0))
        )
        s.addFaces(listOf(flat(0.0, 1.0, 0.0)))
        s.addFaces(listOf(flat(0.0, 3.0, 0.02)))              // та сама підлога, видно більше
        assertEquals(1, s.faces.size)
        assertTrue(abs(s.faces[0].area - 6.0) < 0.01)
        s.addFaces(listOf(flat(0.0, 1.5, 0.7)))               // стіл окремо
        assertEquals(2, s.faces.size)
        s.addFaces(listOf(flat(0.0, 1.0, 0.01)))              // менший шматок підлоги нічого не псує
        assertEquals(2, s.faces.size)
        assertTrue(s.faces.any { abs(it.area - 6.0) < 0.01 })
        val wall = Scan.Face(Scan.Kind.WALL, Vec(0.0, 0.0, 1.0), listOf(Vec(0.0, 0.0, 0.0), Vec(2.0, 0.0, 0.0), Vec(2.0, 2.0, 0.0), Vec(0.0, 2.0, 0.0)))
        assertTrue(wall.covers(Vec(1.0, 1.0, 0.0)) && !wall.covers(Vec(3.0, 1.0, 0.0)) && abs(wall.area - 4) < 0.01)
        // лінії сітки не виходять за край
        val l = s.mesh().lines.getValue(Scan.Kind.FLAT)
        for (i in l.indices step 3) assertTrue("${l[i]}", l[i] in -0.01f..3.01f && l[i + 2] in -0.01f..2.01f)
    }
}
