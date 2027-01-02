package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Лінія на підлозі, по якій їде робот. Гострі кути заокруглено: колеса їдуть дугою,
 * а не зупиняються на кожному повороті.
 */
class Loop private constructor(val points: List<Vec>) {
    private val lengths = DoubleArray(points.size + 1)
    val length: Double

    init {
        for (i in points.indices) {
            lengths[i + 1] = lengths[i] + points[i].floorDistance(points[(i + 1) % points.size])
        }
        length = lengths.last()
    }

    /** Точка на лінії за s метрів від початку; лінія замкнена, тож s може бути будь-яким. */
    fun at(s: Double): Vec {
        val m = ((s % length) + length) % length
        var i = lengths.indexOfLast { it <= m }.coerceIn(0, points.size - 1)
        while (i < points.size - 1 && lengths[i + 1] - lengths[i] < 1e-9) i++
        val a = points[i]
        val b = points[(i + 1) % points.size]
        val part = lengths[i + 1] - lengths[i]
        return if (part < 1e-9) a else a + (b - a) * ((m - lengths[i]) / part)
    }

    /** Найближче місце лінії до p; шукаємо від from до to метрів. */
    fun nearest(p: Vec, from: Double, to: Double): Double {
        var best = from
        var bestD = Double.MAX_VALUE
        var s = from
        while (s <= to) {
            val d = at(s).floorDistance(p)
            if (d < bestD) {
                bestD = d
                best = s
            }
            s += 0.03
        }
        return best
    }

    companion object {
        const val ROUND = 0.45                 // за стільки метрів до кута починаємо дугу
        const val MIN_LENGTH = 1.5

        /** Площа зі знаком; плюс - за годинником, якщо дивитись зверху. */
        fun area(p: List<Vec>): Double {
            var sum = 0.0
            for (i in p.indices) {
                val a = p[i]
                val b = p[(i + 1) % p.size]
                sum += a.x * b.z - b.x * a.z
            }
            return sum / 2
        }

        /** null - кутів замало або лінія надто коротка. */
        fun of(corners: List<Vec>, clockwise: Boolean): Loop? {
            val clean = corners.filterIndexed { i, p -> i == 0 || p.floorDistance(corners[i - 1]) > 0.05 }.toMutableList()
            while (clean.size > 1 && clean.first().floorDistance(clean.last()) <= 0.05) clean.removeAt(clean.size - 1)
            if (clean.size < 3) return null
            val order = if ((area(clean) > 0) == clockwise) clean else clean.reversed()
            val out = ArrayList<Vec>()
            for (i in order.indices) {
                val before = order[(i + order.size - 1) % order.size]
                val corner = order[i]
                val after = order[(i + 1) % order.size]
                val cut1 = min(ROUND, before.floorDistance(corner) * 0.45)
                val cut2 = min(ROUND, after.floorDistance(corner) * 0.45)
                val a = corner + (before - corner) * (cut1 / before.floorDistance(corner))
                val b = corner + (after - corner) * (cut2 / after.floorDistance(corner))
                for (k in 0..6) {                 // крива від a до b, яку тягне до себе кут
                    val t = k / 6.0
                    out += a * ((1 - t) * (1 - t)) + corner * (2 * t * (1 - t)) + b * (t * t)
                }
            }
            val loop = Loop(out)
            return if (loop.length < MIN_LENGTH) null else loop
        }

        /** Прибирає зайві точки з лінії, намальованої пальцем. */
        fun simplify(p: List<Vec>, tolerance: Double = 0.08): List<Vec> {
            if (p.size < 3) return p
            val a = p.first()
            val b = p.last()
            val len = a.floorDistance(b)
            var worst = 0.0
            var at = 0
            for (i in 1 until p.size - 1) {
                val d = if (len < 1e-6) p[i].floorDistance(a)
                else abs((b.x - a.x) * (p[i].z - a.z) - (b.z - a.z) * (p[i].x - a.x)) / max(len, 1e-9)
                if (d > worst) {
                    worst = d
                    at = i
                }
            }
            if (worst < tolerance) return listOf(a, b)
            return simplify(p.subList(0, at + 1), tolerance).dropLast(1) + simplify(p.subList(at, p.size), tolerance)
        }

        /** Між якими сусідами поставити новий кут, щоб лінія подовжилась найменше: його номер у списку. */
        fun place(p: List<Vec>, q: Vec): Int {
            if (p.size < 3) return p.size
            return p.indices.minByOrNull { i ->
                val b = p[(i + 1) % p.size]
                p[i].floorDistance(q) + q.floorDistance(b) - p[i].floorDistance(b)
            }!! + 1
        }

        /** Переставляє кути так, щоб лінія себе не перетинала. Самі місця лишаються. */
        fun untangle(p: List<Vec>): List<Vec> {
            val out = p.toMutableList()
            repeat(300) {
                val pair = crossing(out) ?: return out
                out.subList(pair.first + 1, pair.second + 1).reverse()
            }
            return out
        }

        /** Чи перетинає лінія сама себе: такий периметр їхати не варто. */
        fun crosses(p: List<Vec>) = crossing(p) != null

        private fun crossing(p: List<Vec>): Pair<Int, Int>? {
            fun side(a: Vec, b: Vec, c: Vec) = (b.x - a.x) * (c.z - a.z) - (b.z - a.z) * (c.x - a.x)
            for (i in p.indices) for (j in i + 1 until p.size) {
                if (j == i + 1 || i == 0 && j == p.size - 1) continue
                val a = p[i]
                val b = p[(i + 1) % p.size]
                val c = p[j]
                val d = p[(j + 1) % p.size]
                if (side(a, b, c) * side(a, b, d) < 0 && side(c, d, a) * side(c, d, b) < 0) return i to j
            }
            return null
        }
    }
}
