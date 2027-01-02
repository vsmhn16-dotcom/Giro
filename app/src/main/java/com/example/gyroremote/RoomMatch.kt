package com.example.gyroremote

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Знаходить місце телефона за формою кімнати: накладає те, що камера бачить зараз (стіни, меблі,
 * підлогу), на відскановану карту. Мітка при цьому лише підказує, де шукати: її кут здалеку
 * легко сплутати з дзеркальним, а стіни не сплутаєш.
 */
class RoomMatch(map: Scan.Tiles, mapFloor: Double) {
    /** world -> карта: поворот і зсув; score - яка частка побаченого лягла на карту, 0..1. */
    class Place(val turn: Double, val x: Double, val z: Double, val score: Double) {
        fun of(p: Vec) = p.turned(turn) + Vec(x, 0.0, z)
    }

    /** Те, що видно зараз, у координатах ARCore: точки стін з напрямками і точки підлоги. */
    class View(val walls: FloatArray, val floor: FloatArray, val eye: Vec) {
        val n get() = walls.size / 4

        /** Куди дивиться більшість стін, і яка частка (0..0.5) дивиться впоперек: 0 - видно одну стіну. */
        val facing: Vec
        val corner: Double

        init {
            var xx = 0.0
            var zz = 0.0
            var xz = 0.0
            for (i in walls.indices step 4) {
                val x = walls[i + 2].toDouble()
                val z = walls[i + 3].toDouble()
                xx += x * x
                zz += z * z
                xz += x * z
            }
            val sum = max(1e-9, xx + zz)
            val wide = hypot(xx - zz, 2 * xz)
            corner = (1 - wide / sum) / 2
            val a = atan2(2 * xz, xx - zz) / 2
            facing = Vec(cos(a), 0.0, sin(a))
        }

        companion object {
            /** walls: x, z, nx, nz підряд; floor: x, z. */
            fun of(t: Scan.Tiles, floorY: Double, eye: Vec): View {
                val w = ArrayList<Float>()
                val f = ArrayList<Float>()
                for (i in 0 until t.n) {
                    val k = t.kindOf(i)
                    if (k == Scan.Kind.UNKNOWN) continue
                    if (k == Scan.Kind.FLOOR) {
                        f += t.at[i * 3]
                        f += t.at[i * 3 + 2]
                    } else if (abs(t.dir[i * 3 + 1]) < 0.5f && t.at[i * 3 + 1] - floorY in 0.12..1.9) {
                        w += t.at[i * 3]
                        w += t.at[i * 3 + 2]
                        w += t.dir[i * 3]
                        w += t.dir[i * 3 + 2]
                    }
                }
                return View(w.toFloatArray(), f.toFloatArray(), eye)
            }
        }
    }

    private val step = 0.05
    private val x0: Double
    private val z0: Double
    private val w: Int
    private val h: Int

    /** Відстань до найближчої стіни, яка дивиться приблизно в цей бік; 4 боки. */
    private val near: Array<FloatArray>
    private val open: BooleanArray                           // вільна підлога: стіні тут узятись нема звідки
    private val solid: BooleanArray                          // тут стіна або меблі: підлоги бути не може
    private val spots: FloatArray                            // середини вільної підлоги: де може бути телефон
    val usable: Boolean

    /** Наскільки добре сходилось друге за якістю місце. */
    var doubt = 0.0
        private set

    init {
        val wall = ArrayList<Int>()
        val ground = ArrayList<Int>()
        var ax = 1e9
        var az = 1e9
        var bx = -1e9
        var bz = -1e9
        for (i in 0 until map.n) {
            val k = map.kindOf(i)
            if (k == Scan.Kind.UNKNOWN) continue
            if (k == Scan.Kind.FLOOR) ground += i
            else if (abs(map.dir[i * 3 + 1]) < 0.5f && map.at[i * 3 + 1] - mapFloor in 0.12..1.9) wall += i
            else continue
            ax = min(ax, map.at[i * 3].toDouble())
            bx = max(bx, map.at[i * 3].toDouble())
            az = min(az, map.at[i * 3 + 2].toDouble())
            bz = max(bz, map.at[i * 3 + 2].toDouble())
        }
        usable = wall.size > 150
        x0 = (if (usable) ax else 0.0) - 1.0
        z0 = (if (usable) az else 0.0) - 1.0
        w = if (usable) min(1200, ((bx - x0 + 1) / step).toInt() + 1) else 1
        h = if (usable) min(1200, ((bz - z0 + 1) / step).toInt() + 1) else 1
        near = Array(4) { FloatArray(w * h) { 9f } }
        open = BooleanArray(w * h)
        solid = BooleanArray(w * h)
        val centers = ArrayList<Float>()
        if (usable) {
            val high = ByteArray(w * h)
            for (i in wall) {
                val c = cell(map.at[i * 3].toDouble(), map.at[i * 3 + 2].toDouble())
                if (c < 0) continue
                if (high[c] < 9) high[c]++
                for (q in 0..3) {
                    // квадратик належить до двох сусідніх боків, щоб межа між ними не різала стіну
                    if (map.dir[i * 3] * sin(q * PI / 2) + map.dir[i * 3 + 2] * cos(q * PI / 2) > 0.45) near[q][c] = 0f
                }
            }
            for (i in ground) cell(map.at[i * 3].toDouble(), map.at[i * 3 + 2].toDouble()).let { if (it >= 0) open[it] = true }
            for (c in high.indices) if (high[c] >= 2) {
                solid[c] = true
                open[c] = false
            }
            for (q in 0..3) spread(near[q])
            val all = FloatArray(w * h) { c -> near.minOf { it[c] } }
            for (c in open.indices) {
                if (!open[c]) continue
                // вільна підлога - лише та, що далеко від усіх стін: біля самої стіни похибка звична
                if (all[c] < 0.2f) open[c] = false
                if (all[c] > 0.15f && c % w % 5 == 0 && c / w % 5 == 0) {
                    centers += (x0 + (c % w + 0.5) * step).toFloat()
                    centers += (z0 + (c / w + 0.5) * step).toFloat()
                }
            }
        }
        spots = centers.toFloatArray()
    }

    private fun cell(x: Double, z: Double): Int {
        val i = ((x - x0) / step).toInt()
        val k = ((z - z0) / step).toInt()
        return if (i < 0 || k < 0 || i >= w || k >= h) -1 else k * w + i
    }

    /** Карта відстаней у метрах: два проходи. */
    private fun spread(d: FloatArray) {
        val a = step.toFloat()
        val b = (step * sqrt(2.0)).toFloat()
        fun take(i: Int, x: Int, z: Int, c: Float) {
            if (x < 0 || z < 0 || x >= w || z >= h) return
            val v = d[z * w + x] + c
            if (v < d[i]) d[i] = v
        }
        for (z in 0 until h) for (x in 0 until w) {
            val i = z * w + x
            take(i, x - 1, z, a)
            take(i, x, z - 1, a)
            take(i, x - 1, z - 1, b)
            take(i, x + 1, z - 1, b)
        }
        for (z in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = z * w + x
            take(i, x + 1, z, a)
            take(i, x, z + 1, a)
            take(i, x + 1, z + 1, b)
            take(i, x - 1, z + 1, b)
        }
    }

    /** reach - відхилення, при якому точка ще рахується; грубий пошук бере більше. */
    private fun score(v: View, every: Int, turn: Double, x: Double, z: Double, reach: Double): Double {
        val c = cos(turn)
        val s = sin(turn)
        var sum = 0.0
        var all = 0
        var i = 0
        while (i < v.walls.size) {
            val px = v.walls[i] * c + v.walls[i + 1] * s + x
            val pz = -v.walls[i] * s + v.walls[i + 1] * c + z
            all++
            val k = cell(px, pz)
            if (k >= 0) {
                val nx = v.walls[i + 2] * c + v.walls[i + 3] * s
                val nz = -v.walls[i + 2] * s + v.walls[i + 3] * c
                val q = if (abs(nx) > abs(nz)) (if (nx > 0) 1 else 3) else (if (nz > 0) 0 else 2)
                val d = near[q][k]
                if (d < reach) sum += 1 - 0.5 * d / reach else if (open[k]) sum -= 0.6
            }
            i += 4 * every
        }
        if (all == 0) return 0.0
        // підлога там, де на карті меблі чи стіна, - теж не сходиться
        var bad = 0
        var floor = 0
        i = 0
        while (i < v.floor.size) {
            val k = cell(v.floor[i] * c + v.floor[i + 1] * s + x, -v.floor[i] * s + v.floor[i + 1] * c + z)
            floor++
            if (k < 0 || solid[k]) bad++
            i += 2 * every * 2
        }
        return sum / all - if (floor > 10) 0.8 * bad / floor else 0.0
    }

    fun check(v: View, p: Place) = Place(p.turn, p.x, p.z, score(v, 1, p.turn, p.x, p.z, 0.15))

    /** Спускаємось до найкращого сусіднього положення. */
    private fun polish(v: View, start: Place, wide: Boolean): Place {
        var best = start
        val every = max(1, v.n / 400)
        var move = if (wide) 0.12 else 0.06
        var turn = if (wide) 0.05 else 0.025
        var reach = if (wide) 0.25 else 0.18
        best = Place(best.turn, best.x, best.z, score(v, every, best.turn, best.x, best.z, reach))
        while (move > 0.008) {
            var better = false
            for (k in 0 until 6) {
                val d = if (k % 2 == 0) 1 else -1
                // повертаємо довкола телефона, інакше разом із поворотом їхало б і місце
                val t = if (k / 2 == 0) best.turn + d * turn else best.turn
                val here = best.of(v.eye)
                val e = v.eye.turned(t)
                val x = here.x - e.x + if (k / 2 == 1) d * move else 0.0
                val z = here.z - e.z + if (k / 2 == 2) d * move else 0.0
                val s = score(v, every, t, x, z, reach)
                if (s > best.score + 1e-6) {
                    best = Place(t, x, z, s)
                    better = true
                }
            }
            if (!better) {
                move /= 2
                turn /= 2
                reach = max(0.10, reach * 0.8)
                best = Place(best.turn, best.x, best.z, score(v, every, best.turn, best.x, best.z, reach))
            }
        }
        return check(v, best)
    }

    /** Поправка біля вже відомого місця. */
    fun near(v: View, p: Place) = polish(v, p, false)

    /**
     * Шукає місце з нуля. anchors - пари «мітка на карті, мітка зараз»: тоді телефон може бути лише
     * так, щоб мітка збіглась. Без них перевіряє всю кімнату. null - не схоже ні на що або схоже на
     * два різні місця: краще не знати, ніж показати хибне.
     */
    fun find(v: View, anchors: List<Pair<Vec, Vec>>): Place? {
        if (!usable || v.n < 40) return null
        val every = max(1, v.n / 120)
        val found = ArrayList<Place>()
        for (a in 0 until 72) {
            val turn = a * PI / 36
            var best: Place? = null
            fun tryAt(x: Double, z: Double) {
                val s = score(v, every, turn, x, z, 0.35)
                if (s > (best?.score ?: 0.1)) best = Place(turn, x, z, s)
            }
            if (anchors.isNotEmpty()) for ((m, e) in anchors) {
                val r = e.turned(turn)
                for (dx in -2..2) for (dz in -2..2) tryAt(m.x - r.x + dx * 0.2, m.z - r.z + dz * 0.2)
            } else {
                val e = v.eye.turned(turn)
                for (i in spots.indices step 2) tryAt(spots[i] - e.x, spots[i + 1] - e.z)
            }
            best?.let { found += it }
        }
        val top = found.sortedByDescending { it.score }.take(10).map { polish(v, it, true) }.sortedByDescending { it.score }
        val best = top.firstOrNull() ?: return null
        val rival = top.firstOrNull { abs(wrapAngle(it.turn - best.turn)) > 0.35 || (it.of(v.eye) - best.of(v.eye)).length > 0.5 }
        if (best.score < GOOD) return null
        // прямокутна кімната, повернута на пів оберта, теж майже сходиться: рішають меблі
        doubt = rival?.score ?: 0.0
        if (rival != null && (rival.score > best.score - 0.05 || 1 - rival.score < (1 - best.score) * 1.6)) return null
        return best
    }

    companion object {
        const val GOOD = 0.5
        const val POOR = 0.25
    }
}
