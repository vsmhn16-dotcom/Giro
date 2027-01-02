package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Один упізнаний кут: де він на карті і де стояла камера - у світі ARCore та на карті біля цього кута.
 * marked - місце кута у світі, якщо людина позначила його сама.
 */
class CornerLook(
    val name: String, val corner: Vec, val eyeWorld: Vec, val eyeMap: Vec, val turn: Double, val ms: Long, val marked: Vec? = null
) {
    /** Де кут насправді; k - у скільки разів карта більша за світ. */
    fun world(k: Double) = marked ?: (eyeWorld + ((corner - eyeMap) * (1 / k)).turned(-turn))
}

/**
 * Розтягує карту так, щоб її кути стали туди, де вони насправді. Спершу рівномірно, а те, що
 * лишилось, плавно розходиться від кожного кута: сусідні стіни не ламаються.
 */
class Stretch private constructor(
    /** У скільки разів кімната більша за карту. */
    val grow: Double,
    /** Поворот світу ARCore на нову карту. */
    val turn: Double,
    private val onMap: Vec, private val inWorld: Vec, private val floor: Double, private val corners: List<Vec>, worlds: List<Vec>
) {
    private val rest = corners.indices.map { i -> flat(place(worlds[i]) - even(corners[i])) }

    /** На скільки найбільше кут стояв не там, метри; rough - те саме після рівномірного розтягування. */
    val worst = corners.indices.maxOf { i -> place(worlds[i]).floorDistance(corners[i]) }
    val rough = rest.maxOf { it.length }

    /** Точка світу ARCore на новій карті; висота не важлива. */
    fun place(world: Vec) = flat(world - inWorld).turned(turn) + flat(onMap)

    /** Зсув нової карти відносно світу ARCore. */
    val shift get() = flat(onMap) - flat(inWorld).turned(turn)

    private fun even(p: Vec) = flat(onMap) + flat(p - onMap) * grow

    private fun extra(p: Vec): Vec {
        var x = 0.0
        var z = 0.0
        var all = 1 / 16.0                                   // далеко від усіх кутів - лише рівномірно
        for (i in corners.indices) {
            val d = corners[i].floorDistance(p)
            val w = 1 / (d * d + 0.09)
            x += rest[i].x * w
            z += rest[i].z * w
            all += w
        }
        return Vec(x / all, 0.0, z / all)
    }

    /** Стара точка карти на новій карті. */
    fun of(p: Vec): Vec {
        val q = even(p) + extra(p)
        return Vec(q.x, floor + (p.y - floor) * grow, q.z)
    }

    /** Навпаки: звідки ця точка нової карти взялась. */
    fun back(q: Vec): Vec {
        var p = flat(onMap) + flat(q - onMap) * (1 / grow)
        repeat(5) { p = flat(onMap) + (flat(q) - extra(p) - flat(onMap)) * (1 / grow) }
        return Vec(p.x, floor + (q.y - floor) / grow, p.z)
    }

    /** Кут на фото разом із камерою, яка його знімала. */
    fun of(c: CornerPhoto): CornerPhoto {
        val at = of(c.corner)
        val s = c.seat
        return CornerPhoto(
            c.name, c.photo, c.degrees, c.glass, Seat(at + (s.eye - c.corner) * grow, s.right, s.down, s.ahead), c.marks, at, c.left, c.right, c.deep?.scaled(grow)
        )
    }

    companion object {
        private fun flat(v: Vec) = Vec(v.x, 0.0, v.z)

        /** Чому розтягнути не вийде; null - усе добре. */
        fun problem(looks: List<CornerLook>): String? {
            if (looks.size < 2) return "Треба побачити щонайменше два кути"
            if (span(looks) < 1.5) return "Ці кути надто близько один до одного. Покажи ще один, подалі"
            val s = measure(looks) ?: return "Кути не сходяться з картою. Почни спочатку"
            if (s.k !in 0.8..1.25) return "Розмір відрізняється надто сильно: схоже, якийсь кут упізнано не той. Почни спочатку"
            if (looks.any { abs(wrapAngle(it.turn - s.turn)) > 0.15 } || s.off > 0.6) return "Один із кутів стоїть зовсім не там. Почни спочатку"
            return null
        }

        fun of(looks: List<CornerLook>, floor: Double): Stretch? {
            if (problem(looks) != null) return null
            val s = measure(looks) ?: return null
            return Stretch(1 / s.k, s.turn, s.onMap, s.inWorld, floor, looks.map { it.corner }, looks.map { it.world(s.k) })
        }

        /**
         * У скільки разів карта більша за світ ARCore цього разу: за двома й більше кутами.
         * Що ближче кути один до одного, то менше віримо. null - замало або не сходиться.
         */
        fun scale(looks: List<CornerLook>): Double? {
            val far = span(looks)
            if (looks.size < 2 || far < 2.0) return null
            val s = measure(looks) ?: return null
            if (s.k !in 0.9..1.1 || s.off > 0.25 || looks.any { abs(wrapAngle(it.turn - s.turn)) > 0.12 }) return null
            return 1 + (s.k - 1) * far * far / (far * far + 0.5)
        }

        private fun span(looks: List<CornerLook>) = looks.maxOfOrNull { a -> looks.maxOf { it.corner.floorDistance(a.corner) } } ?: 0.0

        private class Size(val k: Double, val turn: Double, val onMap: Vec, val inWorld: Vec, val off: Double)

        /** Поворот, зсув і розмір, за яких кути світу найкраще лягають на кути карти. */
        private fun measure(looks: List<CornerLook>): Size? {
            if (looks.size < 2) return null
            var k = 1.0
            var out: Size? = null
            val m = looks.map { flat(it.corner) }
            val cm = m.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b } * (1.0 / m.size)
            repeat(12) {
                // місце кута у світі саме залежить від розміру, тому кілька кіл
                val w = looks.map { flat(it.world(k)) }
                val cw = w.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b } * (1.0 / w.size)
                var s = 0.0
                var c = 0.0
                var all = 0.0
                for (i in m.indices) {
                    val a = m[i] - cm
                    val b = w[i] - cw
                    c += a.x * b.x + a.z * b.z
                    s += a.x * b.z - a.z * b.x
                    all += b.x * b.x + b.z * b.z
                }
                if (all < 1e-6) return null
                val turn = atan2(s, c)
                k = (hypot(s, c) / all).coerceIn(0.5, 2.0)
                out = Size(k, turn, cm, cw, m.indices.maxOf { i -> ((w[i] - cw).turned(turn) * k + cm - m[i]).length })
            }
            return out
        }
    }
}

/** Відстані знімка глибини в іншому масштабі. */
fun Deep.scaled(k: Double) = if (abs(k - 1) < 1e-4) this else
    Deep(w, h, ShortArray(mm.size) { ((mm[it].toInt() and 0xFFFF) * k).toInt().coerceIn(0, 65535).toShort() }, fx, fy, cx, cy)
