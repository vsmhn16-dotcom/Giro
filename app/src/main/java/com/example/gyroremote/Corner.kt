package com.example.gyroremote

import java.util.Random
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Де стояла камера: очі й осі знімка (праворуч, униз, уперед) - на карті або у світі ARCore. */
class Seat(val eye: Vec, val right: Vec, val down: Vec, val ahead: Vec) {
    /** Промінь крізь піксель; довжина вздовж осі камери - 1. */
    fun ray(x: Double, y: Double) = right * x + down * y + ahead

    /** Де на знімку ця точка; null - позаду камери. */
    fun pixel(p: Vec, g: Glass): Pair<Double, Double>? {
        val d = p - eye
        val z = d.dot(ahead)
        return if (z < 0.1) null else d.dot(right) / z * g.fx + g.cx to d.dot(down) / z * g.fy + g.cy
    }

    /** Та сама камера на карті, якщо світ лягає на карту поворотом turn і зсувом. */
    fun moved(turn: Double, shift: Vec, scale: Double = 1.0) = Seat((eye * scale).turned(turn) + shift, right.turned(turn), down.turned(turn), ahead.turned(turn))

    companion object {
        fun of(p: CameraPose) = Seat(
            p.point(Vec(0.0, 0.0, 0.0)), p.direction(Vec(1.0, 0.0, 0.0)), p.direction(Vec(0.0, 1.0, 0.0)), p.direction(Vec(0.0, 0.0, 1.0))
        )
    }
}

/** Камера у пікселях знімка. */
class Glass(val w: Int, val h: Int, val fx: Double, val fy: Double, val cx: Double, val cy: Double)

/** Знімок глибини поруч із фото: міліметри, 0 - не певен. */
class Deep(val w: Int, val h: Int, val mm: ShortArray, val fx: Double, val fy: Double, val cx: Double, val cy: Double)

/**
 * Фото кута кімнати. На ньому людина позначила три лінії: вертикальну і два краї підлоги, що сходяться
 * в куті. Лінії кажуть, де на карті кожен піксель фото: на підлозі, на лівій чи на правій стіні.
 * marks - пікселі: кут, верх вертикальної, кінець лівої, кінець правої.
 */
class CornerPhoto(
    val name: String, val photo: String, val degrees: Int, val glass: Glass, val seat: Seat, val marks: DoubleArray,
    val corner: Vec, val left: Vec, val right: Vec, val deep: Deep?
) {
    /** Зовнішній кут: ріг шафи чи виступ стіни. Внутрішній: дві стіни сходяться від нас. */
    val outer = isOuter(seat.eye, corner, left, right)

    // шафа не безмежна: її боки кінчаються там, де людина закінчила лінії
    private val longLeft: Double
    private val longRight: Double
    private val highest: Double

    init {
        val m = if (outer) read(seat, glass, marks, corner.y) else null
        val known = m != null && m.error == null
        longLeft = if (known) m!!.leftEnd.floorDistance(corner) * 1.03 else 99.0
        longRight = if (known) m!!.rightEnd.floorDistance(corner) * 1.03 else 99.0
        highest = if (known) m!!.top + 0.02 else 99.0
    }

    /** Місце на карті того, що видно в пікселі. null - не на підлозі й не на цих стінах. */
    fun place(u: Double, v: Double): Vec? {
        val x = (u - glass.cx) / glass.fx
        val y = (v - glass.cy) / glass.fy
        val r = seat.ray(x, y)
        var k = 1e9
        if (r.y < -1e-3) k = (corner.y - seat.eye.y) / r.y
        for ((d, long) in listOf(left to longLeft, right to longRight)) {
            val n = Vec(d.z, 0.0, -d.x)                      // стіна стоїть уздовж d
            val dot = r.dot(n)
            if (abs(dot) < 1e-4) continue
            val t = (corner - seat.eye).dot(n) / dot
            if (t <= 0.1 || t >= k) continue
            val at = seat.eye + r * t
            if ((at - corner).dot(d) in -0.03..long && at.y < highest) k = t
        }
        val z = depth(x, y)
        // меблі й рослини стоять перед стіною: там віримо глибині, на самій стіні - лініям
        if (z > 0 && (k > 1e8 || z < k * 0.92)) k = z
        return if (k < 0.3 || k > FAR) null else seat.eye + r * k
    }

    private fun depth(x: Double, y: Double): Double {
        val d = deep ?: return 0.0
        val u = (x * d.fx + d.cx).toInt()
        val v = (y * d.fy + d.cy).toInt()
        if (u < 1 || v < 1 || u >= d.w - 1 || v >= d.h - 1) return 0.0
        val all = ArrayList<Int>(9)
        for (a in -1..1) for (b in -1..1) (d.mm[(v + a) * d.w + u + b].toInt() and 0xFFFF).let { if (it > 0) all += it }
        if (all.size < 6) return 0.0
        all.sort()
        // край предмета: незрозуміло, про який бік ідеться
        return if (all.last() - all.first() > all[all.size / 2] * 0.06) 0.0 else all[all.size / 2] / 1000.0
    }

    companion object {
        const val FAR = 7.0

        /** Внутрішній кут видно лише зсередини, між двома його стінами; зовнішній - звідусіль, окрім того місця. */
        fun isOuter(eye: Vec, corner: Vec, left: Vec, right: Vec): Boolean {
            val e = eye - corner
            val det = left.x * right.z - left.z * right.x
            if (abs(det) < 1e-6) return false
            return (e.x * right.z - e.z * right.x) / det < -0.05 || (left.x * e.z - left.z * e.x) / det < -0.05
        }

        /** Що означають позначені лінії: кут і напрямки стін у світі, де стоїть seat. */
        class Marked(val corner: Vec, val left: Vec, val right: Vec, val leftEnd: Vec, val rightEnd: Vec, val top: Double, val error: String? = null)

        private fun wrong(s: String) = Vec(0.0, 0.0, 0.0).let { Marked(it, it, it, it, it, 0.0, s) }

        /** floor - висота підлоги в тому ж світі. */
        fun read(seat: Seat, g: Glass, marks: DoubleArray, floor: Double): Marked {
            fun ray(i: Int) = seat.ray((marks[i * 2] - g.cx) / g.fx, (marks[i * 2 + 1] - g.cy) / g.fy)
            fun ground(i: Int): Vec? {
                val r = ray(i)
                if (r.y > -0.02) return null
                val k = (floor - seat.eye.y) / r.y
                return if (k <= 0 || k > 12) null else seat.eye + r * k
            }

            val c = ground(0) ?: return wrong("Постав білу точку туди, де кут стоїть на підлозі")
            val a = ground(2)
            val b = ground(3)
            if (a == null || b == null) return wrong("Кінці білих ліній мають лежати на підлозі")
            if (c.floorDistance(seat.eye) > 6) return wrong("Кут далі ніж 6 м. Підійди ближче і зніми ще раз")
            if (c.floorDistance(a) < 0.15 || c.floorDistance(b) < 0.15) return wrong("Проведи білі лінії довше")
            fun unit(p: Vec) = Vec(p.x - c.x, 0.0, p.z - c.z).let { it * (1 / it.length) }
            val l = unit(a)
            val r = unit(b)
            val angle = Math.toDegrees(acos(l.dot(r).coerceIn(-1.0, 1.0)))
            if (angle < 50 || angle > 140) return wrong("Між білими лініями виходить %.0f°, а в кутку близько 90°. Постав їх точніше".format(angle))
            // рожева: точка вертикалі над кутом, найближча до променя
            val t = ray(1)
            val flat = hypot(t.x, t.z)
            val far = ((c.x - seat.eye.x) * t.x + (c.z - seat.eye.z) * t.z) / max(1e-9, flat * flat)
            val at = seat.eye + t * far
            if (far <= 0 || at.floorDistance(c) > 0.08 + 0.03 * c.floorDistance(seat.eye)) return wrong("Рожева лінія має йти від кута прямо вгору. Посунь її верх")
            if (at.y - floor < 0.15) return wrong("Проведи рожеву лінію вище")
            return Marked(c, l, r, a, b, at.y)
        }

        /** Кут, який уже є на карті серед ліній підлоги. off - як далеко, turn - на скільки повернути, щоб збіглось. */
        class Known(val corner: Vec, val left: Vec, val right: Vec, val off: Double, val turn: Double, val lines: List<Edge>)

        fun known(edges: List<Edge>, corner: Vec, left: Vec, right: Vec, reach: Double = 0.7): Known? {
            val floor = edges.filter { !it.upright && it.length > 0.25 }
            var best: Known? = null
            for (a in floor) for (b in floor) {
                if (a === b) continue
                // напрямок від кута: лінію могли провести в будь-який бік
                val cross = cross(a, b) ?: continue
                if (cross.floorDistance(corner) > reach || gap(a, cross) > 0.5 || gap(b, cross) > 0.5) continue
                val l = away(a, cross)
                val r = away(b, cross)
                val dl = wrapAngle(l.azimuth - left.azimuth)
                val dr = wrapAngle(r.azimuth - right.azimuth)
                if (abs(dl) > 0.35 || abs(dr) > 0.35 || abs(dl - dr) > 0.2) continue
                val k = Known(Vec(cross.x, corner.y, cross.z), l, r, cross.floorDistance(corner), (dl + dr) / 2, listOf(a, b))
                if (k.off < (best?.off ?: 1e9)) best = k
            }
            return best
        }

        /** Усі кути, де сходяться дві лінії підлоги: місце і напрямки обох. */
        fun crossings(edges: List<Edge>): List<Triple<Vec, Vec, Vec>> {
            val floor = edges.filter { !it.upright && it.length > 0.25 }
            val out = ArrayList<Triple<Vec, Vec, Vec>>()
            for (i in floor.indices) for (j in i + 1 until floor.size) {
                val c = cross(floor[i], floor[j]) ?: continue
                if (gap(floor[i], c) < 0.3 && gap(floor[j], c) < 0.3) out += Triple(c, away(floor[i], c), away(floor[j], c))
            }
            return out
        }

        private fun cross(a: Edge, b: Edge): Vec? {
            val u = a.along
            val v = b.along
            val det = u.x * v.z - u.z * v.x
            if (abs(det) < 0.6) return null                  // майже паралельні - не кут
            val k = ((b.a.x - a.a.x) * v.z - (b.a.z - a.a.z) * v.x) / det
            return a.a + u * k
        }

        private fun gap(e: Edge, p: Vec): Double {
            val k = Vec(p.x - e.a.x, 0.0, p.z - e.a.z).dot(e.along)
            val end = Vec(e.b.x - e.a.x, 0.0, e.b.z - e.a.z).length
            return if (k < 0) -k else max(0.0, k - end)
        }

        private fun away(e: Edge, c: Vec): Vec = if (e.a.floorDistance(c) < e.b.floorDistance(c)) e.along else e.along * -1.0
    }
}

/** Повернуте зображення: знімок камери лежить на боці, а людина дивиться на нього прямо. */
class Flip(val w: Int, val h: Int, val degrees: Int) {
    val wide get() = if (degrees % 180 == 0) w else h
    val tall get() = if (degrees % 180 == 0) h else w

    /** Піксель знімка -> місце на повернутій картинці. */
    fun show(u: Double, v: Double): Pair<Double, Double> = when (degrees) {
        90 -> h - v to u
        180 -> w - u to h - v
        270 -> v to w - u
        else -> u to v
    }

    fun back(x: Double, y: Double): Pair<Double, Double> = when (degrees) {
        90 -> y to h - x
        180 -> w - x to h - y
        270 -> w - y to x
        else -> x to y
    }
}

/** Місце камери за деталями, які впізнали на фото. */
object PhotoFix {
    /** world -> карта: поворот turn; eye - де камера на карті; error - ймовірна похибка місця, м. */
    class Found(val turn: Double, val eye: Vec, val hits: Int, val error: Double)

    private const val CLOSE = 0.005                          // рад: приблизно 4 пікселі

    /**
     * rays - напрямки на деталі у світі ARCore, points - ті самі деталі на карті. Вертикаль відома,
     * тож невідомі лише поворот і місце: досить двох деталей, решта голосує.
     */
    fun solve(rays: List<Vec>, points: List<Vec>, rnd: Random): Found? {
        val n = rays.size
        if (n < 8) return null
        val g = rays.map { it * (1 / it.length) }
        var best = 0
        var turn = 0.0
        var eye = Vec(0.0, 0.0, 0.0)
        fun count(t: Double, e: Vec): Int {
            var c = 0
            for (i in 0 until n) if (off(g[i], points[i], t, e) < CLOSE) c++
            return c
        }
        repeat(600) {
            val i = rnd.nextInt(n)
            val j = rnd.nextInt(n)
            if (i == j || points[i].floorDistance(points[j]) < 0.15) return@repeat
            for ((t, e) in two(g[i], points[i], g[j], points[j])) {
                val c = count(t, e)
                if (c > best) {
                    best = c
                    turn = t
                    eye = e
                }
            }
        }
        if (best < 6) return null
        var error = 1.0
        for (round in 0 until 12) {
            // уточнюємо за всіма, що зійшлись; дальші від решти важать менше
            val m = Array(4) { DoubleArray(5) }
            var sum = 0.0
            var used = 0
            for (i in 0 until n) {
                val w0 = off(g[i], points[i], turn, eye)
                if (w0 > CLOSE * 1.5) continue
                val w = if (w0 < CLOSE / 3) 1.0 else CLOSE / 3 / w0
                val (a, b) = sides(g[i])
                val r0 = miss(g[i], a, b, points[i], turn, eye)
                val s = 1e-4
                val steps = listOf(
                    miss(g[i], a, b, points[i], turn + s, eye), miss(g[i], a, b, points[i], turn, eye + Vec(s, 0.0, 0.0)),
                    miss(g[i], a, b, points[i], turn, eye + Vec(0.0, s, 0.0)), miss(g[i], a, b, points[i], turn, eye + Vec(0.0, 0.0, s))
                )
                for (axis in 0..1) {
                    val r = if (axis == 0) r0.first else r0.second
                    val j = DoubleArray(4) { k -> ((if (axis == 0) steps[k].first else steps[k].second) - r) / s }
                    for (p in 0..3) {
                        for (q in 0..3) m[p][q] += w * j[p] * j[q]
                        m[p][4] -= w * j[p] * r
                    }
                    sum += w * r * r
                }
                used++
            }
            if (used < 6) return null
            for (p in 0..3) m[p][p] += 1e-9
            val back = Array(4) { p -> DoubleArray(4) { q -> if (p == q) 1.0 else 0.0 } }
            val x = gauss(m, back) ?: return null
            turn = wrapAngle(turn + x[0])
            eye += Vec(x[1], x[2], x[3])
            val noise = sum / max(1, 2 * used - 4)
            error = sqrt(noise * (abs(back[1][1]) + abs(back[3][3])))
            if (abs(x[0]) < 1e-6 && Vec(x[1], x[2], x[3]).length < 1e-5) break
        }
        return Found(turn, eye, count(turn, eye), error)
    }

    /** Кут між тим, що видно, і тим, де деталь мала б бути. */
    private fun off(g: Vec, p: Vec, turn: Double, eye: Vec): Double {
        val d = (p - eye).turned(-turn)
        val len = d.length
        if (len < 0.1) return 9.0
        val c = d.dot(g) / len
        return if (c < 0.9) 9.0 else sqrt(max(0.0, 2 - 2 * min(1.0, c)))
    }

    private fun sides(g: Vec): Pair<Vec, Vec> {
        val up = if (abs(g.y) < 0.9) Vec(0.0, 1.0, 0.0) else Vec(1.0, 0.0, 0.0)
        val a = Vec(up.y * g.z - up.z * g.y, up.z * g.x - up.x * g.z, up.x * g.y - up.y * g.x).let { it * (1 / it.length) }
        return a to Vec(g.y * a.z - g.z * a.y, g.z * a.x - g.x * a.z, g.x * a.y - g.y * a.x)
    }

    private fun miss(g: Vec, a: Vec, b: Vec, p: Vec, turn: Double, eye: Vec): Pair<Double, Double> {
        val d = (p - eye).turned(-turn).let { it * (1 / max(0.1, it.length)) }
        return a.dot(d) to b.dot(d)
    }

    /** Поворот і місце за двома деталями, коли відомо, де низ. */
    private fun two(g1: Vec, p1: Vec, g2: Vec, p2: Vec): List<Pair<Double, Vec>> {
        val h1 = hypot(g1.x, g1.z)
        val h2 = hypot(g2.x, g2.z)
        if (h1 < 0.2 || h2 < 0.2) return emptyList()
        // s1, s2 - відстані по підлозі
        val v1 = g1.y / h1
        val v2 = g2.y / h2
        val c = (g1.x * g2.x + g1.z * g2.z) / (h1 * h2)
        val dy = p1.y - p2.y
        val far = p1.floorDistance(p2)
        val out = ArrayList<Pair<Double, Vec>>(2)
        fun add(s1: Double, s2: Double) {
            if (s1 < 0.2 || s2 < 0.2 || s1 > 9 || s2 > 9) return
            val a = Vec(g1.x / h1 * s1 - g2.x / h2 * s2, 0.0, g1.z / h1 * s1 - g2.z / h2 * s2)
            val t = wrapAngle((p1 - p2).azimuth - a.azimuth)
            out += t to (p1 - Vec(g1.x / h1 * s1, v1 * s1, g1.z / h1 * s1).turned(t))
        }
        // dy = v1*s1 - v2*s2;  far^2 = s1^2 + s2^2 - 2*c*s1*s2
        val swap = abs(v1) < abs(v2)
        val va = if (swap) -v2 else v1
        val vb = if (swap) -v1 else v2
        if (abs(va) < 1e-3) return out
        // sa = (dy + vb*sb) / va
        val k = vb / va
        val m = dy / va
        val qa = k * k + 1 - 2 * c * k
        val qb = 2 * m * k - 2 * c * m
        val qc = m * m - far * far
        val det = qb * qb - 4 * qa * qc
        if (det < 0 || abs(qa) < 1e-9) return out
        for (sign in intArrayOf(-1, 1)) {
            val sb = (-qb + sign * sqrt(det)) / (2 * qa)
            val sa = m + k * sb
            if (swap) add(sb, sa) else add(sa, sb)
        }
        return out
    }

    /** Розв'язує m[][0..3] * x = m[][4]; back стає оберненою матрицею. */
    private fun gauss(m: Array<DoubleArray>, back: Array<DoubleArray>): DoubleArray? {
        for (i in 0..3) {
            val p = (i..3).maxByOrNull { abs(m[it][i]) }!!
            if (abs(m[p][i]) < 1e-12) return null
            m[i] = m[p].also { m[p] = m[i] }
            back[i] = back[p].also { back[p] = back[i] }
            val d = m[i][i]
            for (j in 0..4) m[i][j] /= d
            for (j in 0..3) back[i][j] /= d
            for (k in 0..3) if (k != i) {
                val f = m[k][i]
                for (j in 0..4) m[k][j] -= f * m[i][j]
                for (j in 0..3) back[k][j] -= f * back[i][j]
            }
        }
        return DoubleArray(4) { m[it][4] }
    }
}
