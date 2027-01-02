package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Сюди приклали мітку-щуп: місце на поверхні й куди поверхня дивиться, у координатах карти. */
class Probe(val at: Vec, val normal: Vec) {
    val upright get() = abs(normal.y) < 0.5
}

/**
 * Мітка-щуп для сканування. Її прикладають до голої стіни чи гладкого столу, де карта глибини
 * сліпа. Мітка точно каже місце й кут поверхні. На карту вона не потрапляє і положення не збиває.
 *
 * Чекаємо, доки мітка завмре, усереднюємо і віддаємо одне прикладання.
 */
class ProbeFinder {
    private class Seen(val at: Vec, val normal: Vec, val distance: Double, val ms: Long)

    private val seen = ArrayDeque<Seen>()
    private var last: Probe? = null

    fun reset() {
        seen.clear()
        last = null
    }

    fun onSight(s: MarkerSight, map: MapFrame): Probe? {
        if (!s.sure || s.distance > 2.0) return null
        seen.addLast(Seen(map.toMap(s.pos), map.turn(s.normal), s.distance, s.ms))
        while (seen.size > 12 || s.ms - seen.first().ms > 3000) seen.removeFirst()
        if (seen.size < 7) return null
        val at = seen.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b.at } * (1.0 / seen.size)
        val sum = seen.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b.normal }
        // ще несуть у руці або кут визначається непевно
        if (sum.length / seen.size < cos(Math.toRadians(9.0))) return null
        if (seen.any { (it.at - at).length > 0.015 + 0.012 * it.distance }) return null
        val p = Probe(at, level(sum * (1 / sum.length)))
        val before = last
        if (before != null && (before.at - at).length < 0.12 && before.normal.dot(p.normal) > 0.97) return null
        last = p
        return p
    }

    /** Кілька градусів нахилу - похибка: стіни прямовисні, столи рівні. */
    private fun level(n: Vec): Vec = when {
        n.y > 0.985 -> Vec(0.0, 1.0, 0.0)
        abs(n.y) < 0.14 -> Vec(n.x, 0.0, n.z).let { it * (1 / it.length) }
        else -> n
    }
}

/** З прикладань складає поверхні: дві мітки на одній стіні заповнюють усе між ними. */
object Probes {
    private const val WALL_R = 0.5                          // скільки поверхні довкола мітки вважаємо рівною
    private const val FLAT_R = 0.3

    fun faces(all: List<Probe>): List<Scan.Face> {
        val groups = ArrayList<ArrayList<Probe>>()
        for (p in all) {
            val g = groups.firstOrNull { g -> g.all { one(it, p) } }
            if (g != null) g += p else groups += arrayListOf(p)
        }
        return groups.map { face(it) }
    }

    /** Чи на одній поверхні. Кут мітки має похибку близько 4 градусів, тож далі допуск більший. */
    private fun one(a: Probe, b: Probe): Boolean {
        val d = b.at - a.at
        val far = d.length
        if (far > 5.0 || a.normal.dot(b.normal) < cos(Math.toRadians(10.0))) return false
        val slack = 0.04 + 0.07 * far
        return abs(d.dot(a.normal)) < slack && abs(d.dot(b.normal)) < slack
    }

    private fun face(g: List<Probe>): Scan.Face {
        val middle = g.fold(Vec(0.0, 0.0, 0.0)) { a, p -> a + p.at } * (1.0 / g.size)
        val sum = g.fold(Vec(0.0, 0.0, 0.0)) { a, p -> a + p.normal }
        var n = sum * (1 / sum.length)
        if (abs(n.y) < 0.05) {
            // дві далекі мітки кажуть напрямок стіни точніше, ніж кут кожної
            val a = g.minByOrNull { (it.at - middle).dot(Vec(n.z, 0.0, -n.x)) }!!.at
            val b = g.maxByOrNull { (it.at - middle).dot(Vec(n.z, 0.0, -n.x)) }!!.at
            val along = Vec(b.x - a.x, 0.0, b.z - a.z)
            if (along.length > 0.5) {
                val m = Vec(-along.z, 0.0, along.x) * (1 / along.length)
                n = if (m.dot(n) < 0) m * -1.0 else m
            }
        }
        val (u, v) = Scan.sides(n)
        val r = if (abs(n.y) < 0.5) WALL_R else FLAT_R
        val dots = g.flatMap { p ->
            val d = p.at - middle
            (0 until 12).map { k -> d.dot(u) + r * cos(k * Math.PI / 6) to d.dot(v) + r * sin(k * Math.PI / 6) }
        }
        return Scan.Face(abs(n.y) < 0.5, n, hull(dots).map { middle + u * it.first + v * it.second })
    }

    /** Найменший опуклий багатокутник навколо точок. */
    private fun hull(p: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val s = p.sortedWith(compareBy({ it.first }, { it.second }))
        fun half(list: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
            val out = ArrayList<Pair<Double, Double>>()
            for (q in list) {
                while (out.size >= 2) {
                    val (a, b) = out[out.size - 2] to out[out.size - 1]
                    if ((b.first - a.first) * (q.second - a.second) - (b.second - a.second) * (q.first - a.first) > 0) break
                    out.removeAt(out.size - 1)
                }
                out += q
            }
            return out.dropLast(1)
        }
        return half(s) + half(s.reversed())
    }
}

/** Підказує, як тримати телефон, щоб сканувалось краще. */
class ScanCoach {
    private class Step(val at: Vec, val turn: Double, val ms: Long)

    private val steps = ArrayDeque<Step>()
    private var sure = 1.0
    private var far = 1.5
    private var tip: String? = null
    private var tipMs = 0L

    fun reset() {
        steps.clear()
        sure = 1.0
        far = 1.5
        tip = null
    }

    /** Знімок глибини: частка певних точок 0..1 і звичайна відстань до поверхонь, м; 0 - невідома. */
    fun onDepth(share: Double, distance: Double) {
        sure += (share - sure) * 0.15
        if (distance > 0) far += (distance - far) * 0.2
    }

    /** Порада або null, якщо все гаразд. */
    fun onPose(at: Vec, turn: Double, ms: Long): String? {
        steps.addLast(Step(at, turn, ms))
        while (ms - steps.first().ms > 3000) steps.removeFirst()
        val now = look(ms)
        // порада висить хоча б дві секунди, щоб її встигли прочитати
        if (now != null && (tip == null || now == tip || ms - tipMs > 2000)) {
            if (now != tip) tipMs = ms
            tip = now
        } else if (now == null && ms - tipMs > 2000) tip = null
        return tip
    }

    private fun look(ms: Long): String? {
        val recent = steps.filter { ms - it.ms <= 700 }
        if (recent.size >= 2) {
            val s = (recent.last().ms - recent.first().ms) / 1000.0
            if (s > 0.3) {
                var turned = 0.0
                for (i in 1 until recent.size) turned += abs(wrapAngle(recent[i].turn - recent[i - 1].turn))
                if (Math.toDegrees(turned) / s > 50) return "Повертай телефон повільніше"
                if ((recent.last().at - recent.first().at).length / s > 0.9) return "Іди повільніше"
            }
        }
        if (ms - steps.first().ms > 2500) {
            var turned = 0.0
            for (i in 1 until steps.size) turned += abs(wrapAngle(steps[i].turn - steps[i - 1].turn))
            val moved = steps.maxOf { (it.at - steps.first().at).length }
            if (Math.toDegrees(turned) > 45 && moved < 0.15) return "Не крутись на місці: роби крок убік, тоді видно відстань"
            if (moved < 0.04) return "Поводь телефоном убік на 20-30 см: без руху відстань не міряється"
        }
        if (sure < 0.12) return "Тут гладко, темно або блищить. Приклади мітку-щуп або стань збоку"
        if (far > 3.0) return "Підійди ближче: найкраще 1-2,5 м"
        if (far < 0.45) return "Відійди трохи: найкраще 1-2,5 м"
        return null
    }
}
