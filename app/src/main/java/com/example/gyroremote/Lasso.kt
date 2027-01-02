package com.example.gyroremote

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Магніт ласо: біля місця, куди показує палець, знаходить найчіткішу пряму межу - край підлоги. */
class Magnet {
    /** u, v - точка на межі; angle - куди вона йде на знімку; strong - межа справжня, а не здогад. */
    class Hit(val u: Double, val v: Double, val angle: Double, val strength: Double)

    private var side = 0                                     // з якого боку темніше: межа та сама, поки він не змінився

    fun reset() {
        side = 0
    }

    /** reach - як далеко від пальця шукати, пікселі; hint - u, v, кут: куди лінія мала б іти далі. */
    fun pull(g: ByteArray, w: Int, h: Int, u: Double, v: Double, reach: Double, hint: DoubleArray? = null): Hit? {
        if (u < 8 || v < 8 || u > w - 9 || v > h - 9) return null
        fun at(x: Double, y: Double): Double {
            val i = x.toInt().coerceIn(0, w - 2)
            val j = y.toInt().coerceIn(0, h - 2)
            val a = (x - i).coerceIn(0.0, 1.0)
            val b = (y - j).coerceIn(0.0, 1.0)
            fun p(k: Int) = (g[k].toInt() and 0xFF).toDouble()
            val k = j * w + i
            return (p(k) * (1 - a) + p(k + 1) * a) * (1 - b) + (p(k + w) * (1 - a) + p(k + w + 1) * a) * b
        }

        var mean = 0.0
        fun score(angle: Double, d: Double): Double {
            val c = cos(angle)
            val s = sin(angle)
            val x = u - s * d
            val y = v + c * d
            var sum = 0.0
            var two = 0.0
            var n = 0
            for (k in -6..6) {
                val px = x + c * k * 4
                val py = y + s * k * 4
                if (px < 5 || py < 5 || px > w - 6 || py > h - 6) continue
                val diff = at(px - s * 3, py + c * 3) - at(px + s * 3, py - c * 3)
                sum += diff
                two += diff * diff
                n++
            }
            if (n < 8) return 0.0
            mean = sum / n
            val noise = sqrt(max(0.0, two / n - mean * mean))
            val sure = abs(mean) / (noise + 6)
            return min(abs(mean), 60.0) * sure / (1 + sure)
        }

        fun liked(angle: Double, d: Double, raw: Double): Double {
            var k = exp(-0.5 * (d / (reach * 0.45)).let { it * it })
            if (side != 0 && (mean > 0) == (side > 0)) k *= 1.15
            if (hint != null) {
                val turn = abs(Math.IEEEremainder(angle - hint[2], PI))
                val off = -(u - sin(angle) * d - hint[0]) * sin(hint[2]) + (v + cos(angle) * d - hint[1]) * cos(hint[2])
                k *= 1 + 2.0 * exp(-(turn / 0.12).let { it * it }) * exp(-(off / 5).let { it * it })
            }
            return raw * k
        }

        var best = 0.0
        var angle = 0.0
        var off = 0.0
        for (a in 0 until 20) {
            var d = -reach
            while (d <= reach) {
                val t = a * PI / 20
                val s = liked(t, d, score(t, d))
                if (s > best) {
                    best = s
                    angle = t
                    off = d
                }
                d += 2
            }
        }
        if (best <= 0) return null
        for (step in listOf(0.06 to 1.0, 0.02 to 0.5, 0.01 to 0.25)) {
            val (a0, d0) = angle to off
            for (i in -2..2) for (j in -2..2) {
                val t = a0 + i * step.first
                val d = d0 + j * step.second
                val s = liked(t, d, score(t, d))
                if (s > best) {
                    best = s
                    angle = t
                    off = d
                }
            }
        }
        val raw = score(angle, off)
        if (raw < STRONG) return null
        // нормаль і напрямок разом: бік не повинен мінятись від того, що кут перескочив через 180
        side = if (mean * (if (cos(angle) >= 0) 1 else -1) > 0) 1 else -1
        return Hit(u - sin(angle) * off, v + cos(angle) * off, angle, raw)
    }

    private companion object {
        const val STRONG = 6.0
    }
}

/**
 * Магнітне ласо: збирає точки краю підлоги, поки палець іде вздовж стіни. Дійшло до кута або пройшло
 * метр - точки стають рівною прямою чи дугою. Координати - карта, висота не важлива.
 */
class Lasso(axis: Double? = null) {
    class Dot(val x: Double, val z: Double, val w: Double)

    /** path - дві точки прямої або багато точок дуги; eye - звідки дивились: там підлога. */
    class Piece internal constructor(val arc: Boolean, var path: List<Vec>, val eye: Vec, internal val dots: List<Dot> = emptyList(), internal val from: Vec? = null) {
        val length get() = (1 until path.size).sumOf { path[it].floorDistance(path[it - 1]) }
    }

    private class Line(val x: Double, val z: Double, val ux: Double, val uz: Double, val rms: Double, val worst: Double) {
        fun along(px: Double, pz: Double) = (px - x) * ux + (pz - z) * uz
        fun off(px: Double, pz: Double) = -(px - x) * uz + (pz - z) * ux
        fun at(s: Double) = Vec(x + ux * s, 0.0, z + uz * s)
    }

    private class Ring(val x: Double, val z: Double, val r: Double, val rms: Double)

    private val done = ArrayList<Piece>()
    private val dots = ArrayList<Dot>()                      // точки відрізка, який ще ведемо
    private var eyes = Vec(0.0, 0.0, 0.0)
    private var start: Vec? = null                           // кут, з якого він почався
    private var grown = 0.0                                  // скільки його вже показано рівним
    private var odd = 0
    private var axes = axis                                  // напрямок стін, за модулем 90 градусів

    val last get() = dots.lastOrNull()?.let { Vec(it.x, 0.0, it.z) }

    /** Сирі точки теперішнього відрізка: для малюнка під пальцем. */
    val trail get() = dots.map { Vec(it.x, 0.0, it.z) }

    /** Куди лінія мала б іти далі: точка і напрямок. null - ще не ясно. */
    fun ahead(): Pair<Vec, Vec>? {
        if (dots.size < 8 || far() < 0.3) return null
        val l = line(dots)
        return if (l.worst > TOL * 1.5) null else l.at(l.along(dots.last().x, dots.last().z)) to Vec(l.ux, 0.0, l.uz)
    }

    private fun far() = hypot(dots.last().x - dots.first().x, dots.last().z - dots.first().z)

    /** Палець торкнувся. Продовжуємо стару лінію, якщо почали біля її кінця. */
    fun begin(p: Vec) {
        odd = 0
        val end = last ?: start
        if (end != null && end.floorDistance(p) < 0.3) return
        finish()
        dots.clear()
        start = null
        grown = 0.0
    }

    /** Ще одна точка. true - щойно вирівнявся новий шматок: кут, метр або дуга. */
    fun add(p: Vec, strong: Boolean, eye: Vec): Boolean {
        val l = last
        if (l != null) {
            val step = l.floorDistance(p)
            if (step < 0.025) return false
            if (step > 0.3 && ++odd < 6) return false        // магніт перескочив на іншу лінію
            if (step > 0.3) {                                // ні, це справді нове місце
                finish()
                dots.clear()
                start = null
                grown = 0.0
            }
        }
        odd = 0
        dots += Dot(p.x, p.z, if (strong) 1.0 else 0.25)
        eyes = eye
        return check()
    }

    private fun check(): Boolean {
        if (dots.size < 8 || far() < 0.25) return false
        val l = line(dots)
        val long = length()
        if (l.worst <= TOL) {
            if (long - grown < 1.0) return false
            grown = long
            return true
        }
        val cut = split() ?: return false
        val a = line(dots.subList(0, cut))
        val b = line(dots.subList(cut, dots.size))
        val turn = abs(wrapAngle(atan2(b.ux, b.uz) - atan2(a.ux, a.uz)))
        val two = sqrt((a.rms * a.rms * cut + b.rms * b.rms * (dots.size - cut)) / dots.size)
        val ring = ring(dots)
        val tail = hypot(dots.last().x - dots[cut].x, dots.last().z - dots[cut].z)
        if (turn > 0.5 && two < TOL * 0.7 && tail > 0.17 && (ring == null || two < ring.rms * 0.9)) {
            val rest = ArrayList(dots.subList(cut, dots.size))
            close(dots.subList(0, cut), a, cross(a, b))
            dots.clear()
            dots += rest
            grown = 0.0
            return true
        }
        if (long < 1.0) return false
        if (ring != null && ring.rms < TOL * 0.8 && ring.rms < two * 1.05 && ring.r in 0.15..6.0) {
            curve(dots, ring)
            keepTail()
            return true
        }
        // пряма, яка далі плавно звертає: пряму частину закінчуємо, решту ведемо далі
        if (turn > 0.06 && two < l.rms * 0.65 && hypot(dots[cut].x - dots[0].x, dots[cut].z - dots[0].z) > 0.3) {
            val rest = ArrayList(dots.subList(cut, dots.size))
            close(dots.subList(0, cut), a, if (turn > 0.15) cross(a, b) else null)
            dots.clear()
            dots += rest
            grown = 0.0
            return true
        }
        return false
    }

    /** Палець відпустили: те, що лишилось, теж вирівнюємо. Лінію ще можна продовжити звідси. */
    fun end(): Boolean {
        if (dots.size < 4 || far() < 0.12) return false
        val before = grown
        val l = line(dots)
        val ring = if (length() > 0.4 && l.worst > TOL) ring(dots) else null
        if (ring != null && ring.rms < l.rms * 0.6 && ring.r in 0.15..6.0) {
            curve(dots, ring)
            keepTail()
            return true
        }
        grown = length()
        return grown > before + 0.02
    }

    private fun finish() {
        if (grown > 0 && dots.size >= 4) close(dots, line(dots), null)
    }

    private fun keepTail() {
        val t = dots.last()
        dots.clear()
        dots += t
        grown = 0.0
    }

    /** Усі рівні шматки: закінчені й той, який ще ведемо, якщо він уже показаний. */
    fun pieces(): List<Piece> {
        if (grown <= 0 || dots.size < 4) return done.toList()
        val l = square(line(dots), dots)
        val p = done.lastOrNull()
        val old = p?.path
        val path = ends(l, dots, null)
        if (path[0].floorDistance(path[1]) < 0.12) {
            if (old != null) p.path = old
            return done.toList()
        }
        return done + Piece(false, path, eyes)
    }

    // ==================== Вирівнюємо ====================

    private fun ends(l: Line, list: List<Dot>, corner: Vec?): List<Vec> {
        val s = list.map { l.along(it.x, it.z) }
        val p = done.lastOrNull()
        // сусідній відрізок прямий: справжній кут там, де перетинаються самі лінії
        val from = start
        val a = if (from == null) l.at(s.min()) else if (p != null && !p.arc) {
            val u = p.path[1] - p.path[0]
            val q = Line(p.path[0].x, p.path[0].z, u.x / p.length, u.z / p.length, 0.0, 0.0)
            val c = cross(q, l)
            if (c != null && c.floorDistance(from) < 0.25) c.also { p.path = listOf(p.path[0], it) } else from
        } else from
        return listOf(a, corner ?: l.at(s.max()))
    }

    private fun close(list: List<Dot>, raw: Line, corner: Vec?) {
        val p = done.lastOrNull()
        if (p != null && !p.arc && p.path[1] == start) {
            // та сама стіна, розрізана через тремтіння пальця: складаємо назад
            val u = p.path[1] - p.path[0]
            val both = p.dots + list
            if (abs(u.x * raw.uz - u.z * raw.ux) / p.length < 0.17) line(both).let { if (it.worst <= TOL * 1.2) {
                done.removeAt(done.size - 1)
                start = p.from
                return close(both, it, corner)
            } }
        }
        val l = square(raw, list)
        val old = p?.path
        val from = start
        val path = ends(l, list, corner?.let { l.at(l.along(it.x, it.z)) })
        if (path[0].floorDistance(path[1]) < 0.12) {         // недоведений шматочок у самому куті: його не було
            if (old != null) p.path = old
            return
        }
        done += Piece(false, path, eyes, ArrayList(list), from)
        start = path[1]
        roundOff()
    }

    /** Кілька коротких прямих поспіль, що потроху звертають в один бік, - насправді дуга. */
    private fun roundOff() {
        fun way(p: Piece) = atan2(p.path[1].x - p.path[0].x, p.path[1].z - p.path[0].z)
        var i = done.size - 1
        var side = 0.0
        while (i > 0 && done[i].let { !it.arc && it.length < 0.8 } && done[i - 1].let { !it.arc && it.length < 0.8 }) {
            val turn = wrapAngle(way(done[i]) - way(done[i - 1]))
            if (abs(turn) !in 0.12..1.0 || side * turn < 0) break
            side = turn
            i--
        }
        if (done.size - i < 2) return
        val some = done.subList(i, done.size)
        val all = some.flatMap { it.dots }
        val r = ring(all) ?: return
        val noise = some.maxOf { line(it.dots).rms }
        if (r.r !in 0.15..6.0 || r.rms > max(noise * 1.3, 0.006)) return
        start = some[0].path[0]
        some.clear()
        curve(all, r)
    }

    private fun curve(list: List<Dot>, r: Ring) {
        fun angle(d: Dot) = atan2(d.x - r.x, d.z - r.z)
        val from = angle(list.first())
        // повний поворот рахуємо крок за кроком: дуга може бути довшою за півкола
        var turn = 0.0
        for (i in 1 until list.size) turn += wrapAngle(angle(list[i]) - angle(list[i - 1]))
        val n = max(2, ceil(abs(turn) * r.r / 0.2).toInt())
        val path = (0..n).map { Vec(r.x + sin(from + turn * it / n) * r.r, 0.0, r.z + cos(from + turn * it / n) * r.r) }.toMutableList()
        start?.let { if (it.floorDistance(path[0]) < 0.12) path[0] = it }
        done += Piece(true, path, eyes)
        start = path.last()
    }

    /** Майже вздовж стін кімнати - ставимо точно вздовж. Перша довга лінія сама задає напрямок. */
    private fun square(l: Line, list: List<Dot>): Line {
        val a = atan2(l.ux, l.uz)
        val s = list.map { l.along(it.x, it.z) }
        val half = (s.max() - s.min()) / 2
        val known = axes
        if (known == null) {
            if (half > 0.35) axes = a
            return l
        }
        val off = Math.IEEEremainder(known - a, PI / 2)
        if (abs(off) > 0.09 || abs(off) * half > 0.03) return l
        return Line(l.x, l.z, sin(a + off), cos(a + off), l.rms, l.worst)
    }

    private fun length(): Double {
        var sum = 0.0
        var p = dots[0]
        for (d in dots) {
            val s = hypot(d.x - p.x, d.z - p.z)
            if (s > 0.12) {
                sum += s
                p = d
            }
        }
        return max(sum + hypot(dots.last().x - p.x, dots.last().z - p.z), far())
    }

    private fun cross(a: Line, b: Line): Vec? {
        val det = a.ux * b.uz - a.uz * b.ux
        if (abs(det) < 0.14) return null
        return a.at(((b.x - a.x) * b.uz - (b.z - a.z) * b.ux) / det)
    }

    /** Пряма через точки; одиночні хибні не тягнуть її вбік. */
    private fun line(list: List<Dot>): Line {
        val w = DoubleArray(list.size) { list[it].w }
        var out = Line(list[0].x, list[0].z, 1.0, 0.0, 0.0, 0.0)
        for (round in 0..3) {
            val all = w.sum()
            val x = list.indices.sumOf { list[it].x * w[it] } / all
            val z = list.indices.sumOf { list[it].z * w[it] } / all
            var xx = 0.0
            var zz = 0.0
            var xz = 0.0
            for (i in list.indices) {
                val a = list[i].x - x
                val b = list[i].z - z
                xx += a * a * w[i]
                zz += b * b * w[i]
                xz += a * b * w[i]
            }
            val t = atan2(2 * xz, xx - zz) / 2
            var ux = cos(t)
            var uz = sin(t)
            if ((list.last().x - list.first().x) * ux + (list.last().z - list.first().z) * uz < 0) {
                ux = -ux
                uz = -uz
            }
            out = Line(x, z, ux, uz, 0.0, 0.0)
            for (i in list.indices) w[i] = list[i].w / (1 + (out.off(list[i].x, list[i].z) / 0.02).let { it * it })
        }
        val off = list.map { abs(out.off(it.x, it.z)) }
        val sorted = off.sorted()
        // три сусідні точки осторонь - вже не випадковість: лінія повернула
        val run = (0..list.size - 3).maxOfOrNull { i -> minOf(off[i], off[i + 1], off[i + 2]) } ?: 0.0
        return Line(out.x, out.z, out.ux, out.uz, sqrt(off.sumOf { min(it, 0.06) * min(it, 0.06) } / off.size), max(run, sorted[sorted.size * 9 / 10]))
    }

    /** Де найкраще розрізати на дві прямі. */
    private fun split(): Int? {
        val n = dots.size
        val s = Array(n + 1) { DoubleArray(6) }
        for (i in 0 until n) {
            val d = dots[i]
            val x = d.x - dots[0].x
            val z = d.z - dots[0].z
            val v = doubleArrayOf(d.w, d.w * x, d.w * z, d.w * x * x, d.w * z * z, d.w * x * z)
            for (k in 0..5) s[i + 1][k] = s[i][k] + v[k]
        }
        fun rest(a: Int, b: Int): Double {
            val v = DoubleArray(6) { s[b][it] - s[a][it] }
            val xx = v[3] - v[1] * v[1] / v[0]
            val zz = v[4] - v[2] * v[2] / v[0]
            val xz = v[5] - v[1] * v[2] / v[0]
            return max(0.0, (xx + zz - hypot(xx - zz, 2 * xz)) / 2)
        }
        return (4..n - 4).minByOrNull { rest(0, it) + rest(it, n) }
    }

    /** Коло через точки. */
    private fun ring(list: List<Dot>): Ring? {
        val x0 = list[0].x
        val z0 = list[0].z
        val w = DoubleArray(list.size) { list[it].w }
        var out: Ring? = null
        for (round in 0..3) {
            val m = Array(3) { DoubleArray(4) }
            for (i in list.indices) {
                val x = list[i].x - x0
                val z = list[i].z - z0
                val row = doubleArrayOf(x, z, 1.0, -(x * x + z * z))
                for (a in 0..2) for (b in 0..3) m[a][b] += w[i] * row[a] * row[b]
            }
            for (a in 0..2) {
                val p = (a..2).maxByOrNull { abs(m[it][a]) }!!
                if (abs(m[p][a]) < 1e-9) return null
                m[a] = m[p].also { m[p] = m[a] }
                for (b in 0..2) if (b != a) {
                    val f = m[b][a] / m[a][a]
                    for (c in a..3) m[b][c] -= f * m[a][c]
                }
            }
            val x = -m[0][3] / m[0][0] / 2
            val z = -m[1][3] / m[1][1] / 2
            val r2 = x * x + z * z - m[2][3] / m[2][2]
            if (r2 <= 0) return null
            val r = sqrt(r2)
            val off = list.map { abs(hypot(it.x - x0 - x, it.z - z0 - z) - r) }
            out = Ring(x0 + x, z0 + z, r, sqrt(off.sumOf { min(it, 0.06) * min(it, 0.06) } / off.size))
            for (i in list.indices) w[i] = list[i].w / (1 + (off[i] / 0.02).let { it * it })
        }
        return out
    }

    companion object {
        private const val TOL = 0.028                        // пряма тремтить не більше

        /** Відстань на плані від точки до відрізка. */
        fun away(a: Vec, b: Vec, p: Vec): Double {
            val d = Vec(b.x - a.x, 0.0, b.z - a.z)
            val k = (Vec(p.x - a.x, 0.0, p.z - a.z).dot(d) / max(1e-9, d.dot(d))).coerceIn(0.0, 1.0)
            return p.floorDistance(a + d * k)
        }
    }
}
