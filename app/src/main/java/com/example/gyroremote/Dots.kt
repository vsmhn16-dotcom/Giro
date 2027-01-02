package com.example.gyroremote

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Окремі 3D-точки, які ARCore бачить на будь-якому телефоні: кути, візерунки, краї предметів.
 * Точок небагато, тому вид поверхні визначаємо за сусідами: лежать рівно - стіна чи стіл,
 * лягають на коло - кругле, інакше - просто предмет (вертикальне).
 */
class Dots {
    private class Dot(var at: Vec, var toEye: Vec, var seen: Int)

    /** Латка 10 см: де вона, куди дивиться і чи кругла. */
    class Patch(val round: Boolean, val at: Vec, val normal: Vec)

    companion object {
        const val SIZE = 0.10
        private const val MAX = 30_000
        private const val NEAR = 0.30                      // сусіди, за якими визначаємо поверхню
        private const val MIN_SEEN = 3
        private const val ROUND_OFF = 0.022                // точка на колі, якщо відхилення менше
        private const val ROUND_MIN = 10
    }

    private val dots = HashMap<Int, Dot>()
    val empty get() = dots.isEmpty()

    fun clear() = dots.clear()

    /** Та сама точка приходить з тим самим номером, щоразу точніше: лишаємо останнє місце. */
    fun add(ids: IntArray, xyz: FloatArray, eye: Vec, map: MapFrame) {
        for (i in ids.indices) {
            val p = map.toMap(Vec(xyz[i * 3].toDouble(), xyz[i * 3 + 1].toDouble(), xyz[i * 3 + 2].toDouble()))
            val to = eye - p
            val far = to.length
            if (far < 0.25 || far > 4.0) continue
            val d = dots[ids[i]]
            if (d != null) {
                d.at = p
                d.toEye = to * (1 / far)
                d.seen++
            } else if (dots.size < MAX) dots[ids[i]] = Dot(p, to * (1 / far), 1)
        }
    }

    private fun box(v: Double) = floor(v / NEAR).toInt()
    private fun key(x: Int, y: Int, z: Int) = Triple(x, y, z)

    fun patches(): List<Patch> {
        val sure = dots.values.filter { it.seen >= MIN_SEEN }
        if (sure.isEmpty()) return emptyList()
        val boxes = sure.groupBy { key(box(it.at.x), box(it.at.y), box(it.at.z)) }
        fun around(p: Vec): List<Dot> {
            val out = ArrayList<Dot>()
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) boxes[key(box(p.x) + dx, box(p.y) + dy, box(p.z) + dz)]?.let { out += it }
            return out
        }

        val rnd = Random(1)
        return sure.groupBy { key(floor(it.at.x / SIZE).toInt(), floor(it.at.y / SIZE).toInt(), floor(it.at.z / SIZE).toInt()) }
            .mapNotNull { (_, mine) ->
                val middle = mine.fold(Vec(0.0, 0.0, 0.0)) { a, d -> a + d.at } * (1.0 / mine.size)
                val toEye = mine.fold(Vec(0.0, 0.0, 0.0)) { a, d -> a + d.toEye }
                val wide = around(middle)
                val near = wide.filter { (it.at - middle).length < NEAR }
                if (near.size < 4) return@mapNotNull null    // самотня точка - найчастіше помилка
                val flat = plane(near.map { it.at })
                val side = flat?.let { if (it.dot(toEye) < 0) it * -1.0 else it }
                if (side != null && side.y > 0.8) return@mapNotNull Patch(false, middle, side)
                // велика рівна стіна: далі можна не шукати
                if (side != null && wide.count { abs((it.at - middle).dot(side)) < 0.04 } > wide.size * 0.8) {
                    return@mapNotNull Patch(false, middle, upright(side))
                }
                if (level(middle, near)) return@mapNotNull Patch(false, middle, Vec(0.0, 1.0, 0.0))
                // коло шукаємо й серед рівного: шматок великої вази теж майже плаский
                val round = circle(middle, wide, rnd)
                if (round != null) return@mapNotNull Patch(true, middle, round)
                Patch(false, middle, upright(side ?: toEye))
            }
    }

    /** Той самий напрямок, але рівно вбік. */
    private fun upright(n: Vec): Vec {
        val s = Vec(n.x, 0.0, n.z)
        return if (s.length < 1e-6) Vec(0.0, 0.0, 1.0) else s * (1 / s.length)
    }

    /** Підлога біля стіни: сусіди в двох площинах, але чимала частина - на тій самій висоті й урізнобіч. */
    private fun level(at: Vec, near: List<Dot>): Boolean {
        val same = near.map { it.at }.filter { abs(it.y - at.y) < 0.03 }
        if (same.size < 5 || same.size < near.size * 0.3) return false
        val x = same.sumOf { it.x } / same.size
        val z = same.sumOf { it.z } / same.size
        val xx = same.sumOf { (it.x - x) * (it.x - x) } / same.size
        val zz = same.sumOf { (it.z - z) * (it.z - z) } / same.size
        val xz = same.sumOf { (it.x - x) * (it.z - z) } / same.size
        val narrow = (xx + zz) / 2 - sqrt((xx - zz) * (xx - zz) / 4 + xz * xz)
        return narrow > 0.05 * 0.05
    }

    /** Нормаль рівної ділянки; null - точки на рівну поверхню не лягають. */
    private fun plane(p: List<Vec>): Vec? {
        if (p.size < 5) return null
        val m = p.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b } * (1.0 / p.size)
        val a = Array(3) { DoubleArray(3) }
        for (q in p) {
            val d = doubleArrayOf(q.x - m.x, q.y - m.y, q.z - m.z)
            for (i in 0..2) for (j in 0..2) a[i][j] += d[i] * d[j] / p.size
        }
        // обертання Якобі: власні числа 3x3
        val v = Array(3) { i -> DoubleArray(3) { j -> if (i == j) 1.0 else 0.0 } }
        repeat(12) {
            for ((i, j) in listOf(0 to 1, 0 to 2, 1 to 2)) {
                if (abs(a[i][j]) < 1e-12) continue
                val t = 0.5 * atan2(2 * a[i][j], a[j][j] - a[i][i])
                val c = kotlin.math.cos(t)
                val s = kotlin.math.sin(t)
                for (k in 0..2) {
                    val x = a[k][i]
                    val y = a[k][j]
                    a[k][i] = c * x - s * y
                    a[k][j] = s * x + c * y
                }
                for (k in 0..2) {
                    val x = a[i][k]
                    val y = a[j][k]
                    a[i][k] = c * x - s * y
                    a[j][k] = s * x + c * y
                }
                for (k in 0..2) {
                    val x = v[k][i]
                    val y = v[k][j]
                    v[k][i] = c * x - s * y
                    v[k][j] = s * x + c * y
                }
            }
        }
        val order = listOf(0, 1, 2).sortedBy { a[it][it] }
        val thin = sqrt(max(0.0, a[order[0]][order[0]]))
        val wide = sqrt(max(0.0, a[order[1]][order[1]]))
        if (thin > 0.035 || wide < 0.03 || thin > wide * 0.45) return null
        return Vec(v[0][order[0]], v[1][order[0]], v[2][order[0]])
    }

    /** Вигляд зверху: чи лягає клітинка разом із сусідами на коло. Повертає, куди вона дивиться. */
    private fun circle(at: Vec, around: List<Dot>, rnd: Random): Vec? {
        val p = around.map { it.at }.filter { abs(it.y - at.y) < 0.35 }
        if (p.size < ROUND_MIN) return null
        var best = 0
        var bx = 0.0
        var bz = 0.0
        var br = 0.0
        repeat(40) {
            val a = p[rnd.nextInt(p.size)]
            val b = p[rnd.nextInt(p.size)]
            val k = 2 * ((b.x - a.x) * (at.z - a.z) - (b.z - a.z) * (at.x - a.x))
            if (abs(k) < 1e-4) return@repeat
            // коло через клітинку і дві випадкові точки
            val bb = (b.x - a.x) * (b.x - a.x) + (b.z - a.z) * (b.z - a.z)
            val cc = (at.x - a.x) * (at.x - a.x) + (at.z - a.z) * (at.z - a.z)
            val x = a.x + ((at.z - a.z) * bb - (b.z - a.z) * cc) / k
            val z = a.z + ((b.x - a.x) * cc - (at.x - a.x) * bb) / k
            val r = hypot(at.x - x, at.z - z)
            if (r < 0.05 || r > 0.40) return@repeat
            val n = p.count { abs(hypot(it.x - x, it.z - z) - r) < ROUND_OFF }
            if (n > best) {
                best = n
                bx = x
                bz = z
                br = r
            }
        }
        if (best < ROUND_MIN) return null
        val on = p.filter { abs(hypot(it.x - bx, it.z - bz) - br) < ROUND_OFF }
        // дуга має бути довгою і рівномірною, а всередині кола - порожньо
        val sectors = on.map { ((atan2(it.x - bx, it.z - bz) + PI) / (PI / 6)).toInt().coerceIn(0, 11) }.toSet()
        var run = 0
        var longest = 0
        for (k in 0 until 24) {
            run = if (k % 12 in sectors) run + 1 else 0
            longest = max(longest, run)
        }
        if (longest < 4) return null
        if (p.count { hypot(it.x - bx, it.z - bz) < br - 2 * ROUND_OFF } > on.size * 0.15) return null
        // стіни тягнуться й поза колом, а річ закінчується
        if (p.count { hypot(it.x - bx, it.z - bz) > br + 2 * ROUND_OFF && hypot(it.x - bx, it.z - bz) < br + 0.2 } > on.size * 0.5) return null
        // на прямій лежить менше, ніж на колі: інакше це кут стіни чи шафи
        var line = 0
        repeat(40) {
            val a = on[rnd.nextInt(on.size)]
            val b = on[rnd.nextInt(on.size)]
            val len = hypot(b.x - a.x, b.z - a.z)
            if (len < 0.08) return@repeat
            line = max(line, on.count { abs((b.x - a.x) * (it.z - a.z) - (b.z - a.z) * (it.x - a.x)) / len < ROUND_OFF })
        }
        if (line > on.size * 0.7) return null
        return Vec((at.x - bx) / br, 0.0, (at.z - bz) / br)
    }
}
