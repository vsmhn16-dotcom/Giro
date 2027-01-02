package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sin

/** Справжня кімната 5 на 4 м. Карта менша на 4 % і трохи крива, світ ARCore повернутий. */
class StretchTest {
    private val room = listOf(Vec(0.0, 0.0, 0.0), Vec(5.0, 0.0, 0.0), Vec(5.0, 0.0, 4.0), Vec(0.0, 0.0, 4.0))
    private val rnd = Random(3)
    private val spin = 0.6
    private val shift = Vec(1.0, -1.2, 2.0)

    private fun small(p: Vec) = Vec(p.x * 0.96 + 0.006 * p.z, p.y * 0.96, p.z * 0.96 + 0.01 * sin(p.x))
    private fun world(p: Vec) = (p - shift).turned(-spin)

    /** Кут упізнано за фото: поруч із ним відстані такі, як на карті. */
    private fun look(name: String, at: Vec, noise: Double = 0.005, marked: Boolean = false): CornerLook {
        val eye = at + (Vec(2.5, 1.2, 2.0) - at).let { Vec(it.x, 0.0, it.z) * (1.8 / hypotOf(it)) } + Vec(0.0, 1.2, 0.0)
        fun n() = rnd.nextGaussian() * noise
        val eyeMap = small(at) + (eye - at) * 0.96 + Vec(n(), 0.0, n())
        return CornerLook(name, small(at), world(eye), eyeMap, spin + rnd.nextGaussian() * 0.003, 0, if (marked) world(at) else null)
    }

    private fun hypotOf(v: Vec) = Vec(v.x, 0.0, v.z).length

    @Test
    fun mapGrowsToRoom() {
        for (n in 2..4) for (own in listOf(false, true)) {
            val looks = (0 until n).map { look("Кут $it", room[if (n == 2) it * 2 else it], marked = own && it == 1) }
            val s = Stretch.of(looks, 0.0)!!
            assertEquals(1 / 0.96, s.grow, 0.012)
            // камера й речі на новій карті розходяться так само, як у справжній кімнаті
            fun gap(a: Vec, b: Vec) = s.of(small(a)).floorDistance(s.of(small(b)))
            var worst = 0.0
            repeat(200) {
                val a = Vec(rnd.nextDouble() * 5, 0.0, rnd.nextDouble() * 4)
                val b = Vec(rnd.nextDouble() * 5, 0.0, rnd.nextDouble() * 4)
                worst = maxOf(worst, abs(gap(a, b) - a.floorDistance(b)))
                // і світ ARCore лягає на неї без масштабу
                worst = maxOf(worst, if (n < 3) 0.0 else s.place(world(a)).floorDistance(s.of(small(a))))
                assertTrue((s.back(s.of(a)) - a).length < 1e-4)
            }
            println("розтягнув за $n кутами: ${"%.1f".format(s.grow * 100 - 100)} %, було до ${"%.0f".format(s.worst * 100)} см, лишилось ±${"%.1f".format(worst * 100)} см")
            assertTrue("$worst", worst < 0.07)
        }
    }

    @Test
    fun refusesWrongCorners() {
        val a = look("1", room[0])
        val b = look("2", room[2])
        assertNotNull(Stretch.problem(listOf(a)))
        assertEquals(null, Stretch.problem(listOf(a, b)))
        // той самий кут під двома іменами, переплутані кути
        assertNotNull(Stretch.problem(listOf(a, look("3", room[0] + Vec(0.5, 0.0, 0.0)))))
        val wrong = CornerLook("2", small(room[1]), b.eyeWorld, b.eyeMap - small(room[2]) + small(room[1]), b.turn, 0)
        assertNotNull(Stretch.problem(listOf(a, wrong)))
    }

    /** Без розтягування: лише масштаб на цей запуск, за двома кутами, які трапились у кадрі. */
    @Test
    fun scaleOfThisSession() {
        val k = Stretch.scale(listOf(look("1", room[0]), look("2", room[2])))!!
        assertEquals(0.96, k, 0.01)
        assertEquals(null, Stretch.scale(listOf(look("1", room[0]))))
        val t = RoomTracker()
        t.markers[1] = MapMarker(1, "Мітка", small(Vec(2.0, 1.0, 0.0)), 0.0, false)
        t.startSession()
        val start = Vec(1.0, 1.2, 1.0)
        t.onCamera(world(start), 0.0)
        t.byRoom(spin, 0.0, 0.0, 1000)
        t.rescale(k)
        // стали точно біля першого кута, далі йдемо через усю кімнату
        val at = small(start)
        val e = (world(start) * k).turned(spin)
        t.byRoom(spin, at.x - e.x, at.z - e.z, 2000, "фото")
        t.onCamera(world(Vec(4.5, 1.2, 3.5)), 0.0)
        val off = t.position.floorDistance(small(Vec(4.5, 1.2, 3.5)))
        println("масштаб запуску: через 4 м похибка ${"%.1f".format(off * 100)} см, без нього було б ${"%.1f".format(Vec(3.5, 0.0, 2.5).length * 4)} см")
        assertTrue("$off", off < 0.06)
        assertTrue((t.toMap(t.toWorld(at)) - at).length < 1e-9)
        assertTrue((t.frame.toMap(world(start)) - t.toMap(world(start))).length < 1e-9)
    }

    /** Усе на карті переїжджає разом, а телефон лишається там, де він справді є. */
    @Test
    fun everythingMovesTogether() {
        val t = RoomTracker()
        t.floorY = 0.0
        t.markers[1] = MapMarker(1, "Мітка", small(Vec(2.0, 1.0, 0.0)), 0.0, false)
        val place = Vec(4.0, 0.0, 3.0)
        t.points += MapPoint("Кухня", small(place), 0.0)
        t.loop += small(Vec(1.0, 0.0, 1.0))
        t.edges += Edge(small(room[0]), small(room[1]), false)
        t.startSession()
        t.onFloor(world(Vec(0.0, 0.0, 0.0)).y)
        t.onCamera(world(Vec(3.0, 1.2, 2.0)), 0.0)
        val s = Stretch.of(room.mapIndexed { i, c -> look("$i", c) }, 0.0)!!
        t.stretch(s)
        assertTrue(t.located && t.scale == 1.0)
        assertEquals(1.2, t.position.y, 1e-6)
        val far = t.position.floorDistance(t.points[0].pos)
        println("до точки після розтягування ${"%.3f".format(far)} м, насправді ${"%.3f".format(Vec(3.0, 0.0, 2.0).floorDistance(place))}")
        assertEquals(Vec(3.0, 0.0, 2.0).floorDistance(place), far, 0.03)
        assertEquals(5.0, t.edges[0].length, 0.03)
    }

    /** Скан росте без щілин: площа більша рівно на стільки, на скільки треба. */
    @Test
    fun scanGrowsWithoutGaps() {
        val made = ScanTest()
        for (grow in listOf(1.05, 0.96)) {
            val s = Scan()
            made.scan(s, 0, 200, false)
            val was = s.mesh()
            val a = was.center + Vec(-2.0, 0.0, -1.5)
            val b = was.center + Vec(2.0, 0.0, 1.5)
            fun look(n: String, c: Vec) = c.let { Vec(it.x, 0.0, it.z) }.let { CornerLook(n, it, it * grow, it, 0.0, 0, it * grow) }
            val st = Stretch.of(listOf(look("1", a), look("2", b)), s.floorY!!)!!
            assertEquals(grow, st.grow, 1e-6)
            s.stretch(st)
            val now = s.mesh()
            val floor = now.areas[Scan.Kind.FLOOR.ordinal] / was.areas[Scan.Kind.FLOOR.ordinal]
            val wall = now.areas[Scan.Kind.WALL.ordinal] / was.areas[Scan.Kind.WALL.ordinal]
            println("скан x$grow: підлога x${"%.3f".format(floor)}, стіни x${"%.3f".format(wall)}, треба x${"%.3f".format(grow * grow)}")
            assertEquals(grow * grow, floor, 0.035)
            assertEquals(grow * grow, wall, 0.06)
        }
    }

}
