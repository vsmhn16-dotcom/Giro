package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Рівні стіни з намальованих ліній: з кожного краю підлоги виростає рівна стіна, а скановане сміття
 * біля неї зникає. Якщо лінії обходять кімнату по колу, підлога всередині заповнюється вся.
 */
object Walls {
    private fun flat(v: Vec) = Vec(v.x, 0.0, v.z)

    private class Wall(val a: Vec, val u: Vec, val n: Vec, val length: Double, val top: Double, val low: Boolean)

    fun grow(t: Scan.Tiles, edges: List<Edge>, size: Double, floorY: Double, high: Double, turn: Double): Scan.Tiles {
        val lines = edges.filter { it.drawn && !it.upright && flat(it.b - it.a).length > if (it.curve) 0.05 else 0.2 }
        if (lines.isEmpty() || high <= 0) return t
        val posts = edges.filter { it.drawn && it.upright }
        val ring = contour(lines)
        val middle = ring?.let { r -> r.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b } * (1.0 / r.size) }
            ?: lines.fold(Vec(0.0, 0.0, 0.0)) { a, e -> a + (e.a + e.b) * 0.5 } * (1.0 / lines.size)
        val walls = lines.map { e ->
            val u = e.along
            val m = flat((e.a + e.b) * 0.5)
            var n = Vec(u.z, 0.0, -u.x)
            val onRing = ring != null && away(ring, m) < 0.1
            val to = if (onRing) (if (inside(ring!!, m + n * 0.15)) n else n * -1.0) else if (e.inward.length > 0.5) e.inward else flat(middle - m)
            if (n.dot(to) < 0) n *= -1.0
            // ріг меблів: стіна не вища за рожеву лінію на ньому
            val outer = posts.filter { p ->
                val end = listOf(e.a, e.b).minByOrNull { it.floorDistance(p.a) }!!
                val out = if (end === e.a) u else u * -1.0
                end.floorDistance(p.a) < 0.15 && p.inward.length > 0.5 && p.inward.dot(out) < -0.3
            }.minOfOrNull { it.b.y - floorY }
            val top = if (outer != null) min(high, max(outer, size * 2)) else high
            Wall(Vec(e.a.x, floorY, e.a.z), u, n, flat(e.b - e.a).length, top, top < high - 0.01)
        }
        val out = Scan.Tiles()
        val ground = HashSet<Long>()
        fun cell(p: Vec) = p.turned(turn).let { key(floor(it.x / size).toInt(), floor(it.z / size).toInt()) }
        for (i in 0 until t.n) {
            val p = t.place(i)
            val k = t.kindOf(i)
            val y = t.dir[i * 3 + 1].toDouble()
            val level = abs(y) > 0.85 && abs(p.y - floorY) < 0.12
            if (ring != null) {
                val within = inside(ring, p)
                if (!within && away(ring, p) > 0.03) continue
                if (within && level && k != Scan.Kind.FLOOR) continue      // здогад замінить справжня підлога
            }
            val gone = walls.any { w ->
                val s = flat(p - w.a).dot(w.u)
                if (s < -0.05 || s > w.length + 0.05) return@any false
                if (w.low && p.y > floorY + w.top + 0.05) return@any false
                val o = flat(p - w.a).dot(w.n)
                if (abs(y) > 0.85) o < -size * 0.3 && o > -0.5 else o > -0.5 && o < 0.25
            }
            if (gone) continue
            if (level && k == Scan.Kind.FLOOR) ground += cell(p)
            out.add(p.x, p.y, p.z, t.dir[i * 3].toDouble(), y, t.dir[i * 3 + 2].toDouble(), k, t.half[i].toDouble())
        }
        if (ring != null) {
            val r = ring.map { it.turned(turn) }
            for (x in floor(r.minOf { it.x } / size).toInt()..floor(r.maxOf { it.x } / size).toInt())
                for (z in floor(r.minOf { it.z } / size).toInt()..floor(r.maxOf { it.z } / size).toInt()) {
                    if (key(x, z) in ground) continue
                    val p = Vec((x + 0.5) * size, floorY, (z + 0.5) * size).turned(-turn)
                    if (inside(ring, p)) out.add(p.x, floorY, p.z, 0.0, 1.0, 0.0, Scan.Kind.FLOOR, size * 0.47)
                }
        }
        for (w in walls) {
            val columns = max(1, (w.length / size).roundToInt())
            val rows = max(1, (w.top / size).roundToInt())
            for (c in 0 until columns) for (row in 0 until rows) {
                val p = w.a + w.u * ((c + 0.5) * w.length / columns)
                out.add(p.x, floorY + (row + 0.5) * size, p.z, w.n.x, 0.0, w.n.z, Scan.Kind.WALL, size * 0.47)
            }
        }
        return out
    }

    private fun key(x: Int, z: Int) = (x.toLong() shl 32) or (z.toLong() and 0xFFFFFFFFL)

    /**
     * Обхід кімнати за лініями: кінець однієї з'єднуємо з найближчим кінцем іншої, навіть якщо між ними
     * двері. null - лінії не сходяться в коло.
     */
    fun contour(all: List<Edge>): List<Vec>? {
        val lines = all.filter { !it.upright && flat(it.b - it.a).length > if (it.curve) 0.05 else 0.2 }
        if (lines.size < 3) return null
        fun end(i: Int) = flat(if (i % 2 == 0) lines[i / 2].a else lines[i / 2].b)
        val link = IntArray(lines.size * 2) { -1 }
        val pairs = ArrayList<Triple<Double, Int, Int>>()
        for (i in link.indices) for (j in i + 1 until link.size) if (i / 2 != j / 2) end(i).floorDistance(end(j)).let { if (it <= DOOR) pairs += Triple(it, i, j) }
        for ((_, i, j) in pairs.sortedBy { it.first }) if (link[i] < 0 && link[j] < 0) {
            link[i] = j
            link[j] = i
        }
        var best: List<Vec>? = null
        var most = 1.0                                       // менше за квадратний метр - не кімната
        val seen = BooleanArray(lines.size)
        for (first in lines.indices) {
            if (seen[first]) continue
            val ring = ArrayList<Vec>()
            var at = first * 2
            var count = 0
            while (true) {
                seen[at / 2] = true
                count++
                val out = at xor 1
                val next = link[out]
                if (next < 0) {
                    ring.clear()
                    break
                }
                val a = end(out)
                val b = end(next)
                // кінці не зійшлись: справжній кут там, де перетинаються самі лінії
                val c = cross(lines[out / 2], lines[next / 2])
                if (c != null && c.floorDistance(a) < 0.4 && c.floorDistance(b) < 0.4) ring += c else {
                    ring += a
                    if (a.floorDistance(b) > 0.02) ring += b
                }
                at = next
                if (at / 2 == first) break
                if (count > lines.size) {
                    ring.clear()
                    break
                }
            }
            if (count < 3 || ring.size < 3) continue
            val area = abs(ring.indices.sumOf { i -> ring[i].let { p -> ring[(i + 1) % ring.size].let { q -> p.x * q.z - q.x * p.z } } }) / 2
            if (area > most) {
                most = area
                best = ring
            }
        }
        return best
    }

    private fun cross(a: Edge, b: Edge): Vec? {
        val u = a.along
        val v = b.along
        val det = u.x * v.z - u.z * v.x
        if (abs(det) < 0.3) return null
        val k = ((b.a.x - a.a.x) * v.z - (b.a.z - a.a.z) * v.x) / det
        return flat(a.a) + u * k
    }

    fun inside(ring: List<Vec>, p: Vec): Boolean {
        var c = false
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            if ((a.z > p.z) != (b.z > p.z) && p.x < (b.x - a.x) * (p.z - a.z) / (b.z - a.z) + a.x) c = !c
        }
        return c
    }

    private fun away(ring: List<Vec>, p: Vec): Double = ring.indices.minOf { i ->
        val a = flat(ring[i])
        val d = flat(ring[(i + 1) % ring.size]) - a
        val k = (flat(p - a).dot(d) / max(1e-9, d.dot(d))).coerceIn(0.0, 1.0)
        (a + d * k).floorDistance(p)
    }

    /** Ширший проміжок між лініями - вже не двері. */
    private const val DOOR = 1.1
}
