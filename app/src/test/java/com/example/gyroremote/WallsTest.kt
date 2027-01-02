package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Кімната 4 на 3 м: чотири лінії пальцем, одна з дверима, кінці не зовсім сходяться. */
class WallsTest {
    private fun line(x0: Double, z0: Double, x1: Double, z1: Double) = Edge(Vec(x0, 0.0, z0), Vec(x1, 0.0, z1), false)
    private val room = listOf(
        line(0.05, 0.0, 4.0, 0.0), line(4.0, 2.93, 4.0, 0.1), line(4.0, 3.0, 2.6, 3.0), line(1.7, 3.0, 0.0, 3.0), line(0.0, 3.0, 0.0, 0.05)
    )

    private fun area(t: Scan.Tiles, k: Scan.Kind) = (0 until t.n).filter { t.kindOf(it) == k }.sumOf { (t.half[it] / 0.47).let { h -> h * h } }

    @Test
    fun linesMakeRoom() {
        assertEquals(4, Walls.contour(room)!!.size - 2)          // двері дають два зайві кути
        val t = Scan.Tiles()
        fun add(x: Double, y: Double, z: Double, n: Vec, k: Scan.Kind) = t.add(x, y, z, n.x, n.y, n.z, k, 0.05 * 0.47)
        add(0.08, 1.0, 1.0, Vec(1.0, 0.0, 0.0), Scan.Kind.UNEVEN)          // сміття біля стіни
        add(-0.3, 1.0, 1.0, Vec(1.0, 0.0, 0.0), Scan.Kind.WALL)            // за стіною
        add(6.0, 0.0, 1.0, Vec(0.0, 1.0, 0.0), Scan.Kind.UNKNOWN)          // здогад за кімнатою
        add(2.0, 0.5, 1.5, Vec(1.0, 0.0, 0.0), Scan.Kind.SIDE)             // меблі посередині
        add(2.02, 0.0, 1.02, Vec(0.0, 1.0, 0.0), Scan.Kind.FLOOR)
        val g = Walls.grow(t, room, 0.05, 0.0, 2.0, 0.0)
        assertEquals(12.0, area(g, Scan.Kind.FLOOR), 0.2)
        assertEquals((3.95 + 2.83 + 1.4 + 1.7 + 2.95) * 2.0, area(g, Scan.Kind.WALL), 0.3)
        assertEquals(1, (0 until g.n).count { g.kindOf(it) == Scan.Kind.SIDE })
        assertEquals(0, (0 until g.n).count { g.kindOf(it) == Scan.Kind.UNEVEN || g.kindOf(it) == Scan.Kind.UNKNOWN })
        // усі стіни рівні й дивляться в кімнату
        for (i in 0 until g.n) if (g.kindOf(i) == Scan.Kind.WALL) {
            val p = g.place(i)
            val n = Vec(g.dir[i * 3].toDouble(), 0.0, g.dir[i * 3 + 2].toDouble())
            assertTrue(Walls.inside(Walls.contour(room)!!, p + n * 0.2))
            assertTrue(listOf(abs(p.x), abs(p.x - 4), abs(p.z), abs(p.z - 3)).min() < 1e-6)
        }
        assertEquals(t, Walls.grow(t, room, 0.05, 0.0, 0.0, 0.0))
    }

    /** Одна лінія - одна стіна; ріг шафи не вищий за рожеву лінію. */
    @Test
    fun singleLinesAndFurniture() {
        assertEquals(null, Walls.contour(room.take(3)))
        val one = Walls.grow(Scan.Tiles(), room.take(1), 0.05, 0.0, 1.5, 0.0)
        assertEquals(3.95 * 1.5, area(one, Scan.Kind.WALL), 0.1)
        assertEquals(0.0, area(one, Scan.Kind.FLOOR), 1e-9)
        val side = Vec(1.0, 0.0, 1.0) * -0.7071
        val box = listOf(line(1.0, 1.0, 1.6, 1.0), line(1.0, 1.0, 1.0, 1.5), Edge(Vec(1.0, 0.0, 1.0), Vec(1.0, 0.8, 1.0), true, side))
        box[0].inward = Vec(0.0, 0.0, -1.0)
        box[1].inward = Vec(-1.0, 0.0, 0.0)
        val g = Walls.grow(Scan.Tiles(), box, 0.05, 0.0, 2.0, 0.0)
        assertEquals(1.1 * 0.8, area(g, Scan.Kind.WALL), 0.05)
    }

    /** Без жодного скану: обвів кімнату - і є сітка, за якою телефон може впізнати себе. */
    @Test
    fun worksWithoutScan() {
        val s = Scan()
        s.setLines(room)
        assertTrue(s.nothing)
        s.wallHigh = 2.0
        assertTrue(!s.nothing && s.empty)
        val m = s.mesh()
        assertEquals(12.0, m.areas[Scan.Kind.FLOOR.ordinal], 0.3)
        assertNotNull(m.floorY)
        assertTrue(RoomMatch(m.raw, m.floorY!!).usable)
    }
}
