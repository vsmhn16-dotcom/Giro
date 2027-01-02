package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Сам складає периметр: обходить вільну підлогу на заданій відстані від стін, меблів і ліній. */
object Outline {
    private const val STEP = 0.05
    private const val TALL = 1.2                     // вище за це робот із телефоном проїде

    /** margin - від середини робота до перешкод, м. null - вільної підлоги замало. */
    fun of(t: Scan.Tiles, edges: List<Edge>, floorY: Double, margin: Double): List<Vec>? {
        var x0 = 1e9
        var z0 = 1e9
        var x1 = -1e9
        var z1 = -1e9
        for (i in 0 until t.n) if (t.kindOf(i) == Scan.Kind.FLOOR) {
            x0 = min(x0, t.at[i * 3].toDouble())
            x1 = max(x1, t.at[i * 3].toDouble())
            z0 = min(z0, t.at[i * 3 + 2].toDouble())
            z1 = max(z1, t.at[i * 3 + 2].toDouble())
        }
        if (x0 > x1) return null
        x0 -= 0.3
        z0 -= 0.3
        val w = ((x1 + 0.3 - x0) / STEP).toInt() + 1
        val h = ((z1 + 0.3 - z0) / STEP).toInt() + 1
        if (w.toLong() * h > 4_000_000) return null
        val floor = BooleanArray(w * h)
        val things = ByteArray(w * h)
        for (i in 0 until t.n) {
            val x = ((t.at[i * 3] - x0) / STEP).toInt()
            val z = ((t.at[i * 3 + 2] - z0) / STEP).toInt()
            if (x !in 0 until w || z !in 0 until h) continue
            val k = t.kindOf(i)
            val up = t.at[i * 3 + 1] - floorY
            if (k == Scan.Kind.FLOOR) floor[z * w + x] = true
            else if (k != Scan.Kind.UNKNOWN && up > 0.1 && up < TALL && things[z * w + x] < 100) things[z * w + x]++
        }
        // дірки в підлозі до 30 см - це недоскановане, а не яма
        val ground = shrink(grow(floor, w, h, 3), w, h, 3)
        val wall = BooleanArray(w * h)
        for (z in 1 until h - 1) for (x in 1 until w - 1) {
            if (things[z * w + x] == 0.toByte()) continue
            var n = 0
            for (dx in -1..1) for (dz in -1..1) n += things[(z + dz) * w + x + dx]
            if (n >= 3) wall[z * w + x] = true               // поодинокий квадратик - похибка
        }
        for (e in edges) if (!e.upright) {
            val n = ceil(e.length / (STEP / 2)).toInt()
            for (k in 0..n) {
                val p = e.a + (e.b - e.a) * (k.toDouble() / max(1, n))
                val x = ((p.x - x0) / STEP).toInt()
                val z = ((p.z - z0) / STEP).toInt()
                if (x in 0 until w && z in 0 until h) wall[z * w + x] = true
            }
        }
        val far = distance(w, h) { !ground[it] || wall[it] }
        // кути робот зрізає дугою, тож біля меблів виходить ближче, ніж просили: тоді відступаємо ще
        var best: List<Vec>? = null
        var bestGap = 0.0
        for (extra in 0..5) {
            val line = around(far, w, h, margin + extra * 0.05, x0, z0, floorY) ?: break
            val loop = Loop.of(line, true) ?: break
            val gap = (0..(loop.length / 0.05).toInt()).minOf { k ->
                val p = loop.at(k * 0.05)
                far[((p.z - z0) / STEP).toInt().coerceIn(0, h - 1) * w + ((p.x - x0) / STEP).toInt().coerceIn(0, w - 1)]
            } * STEP
            if (gap > bestGap) {
                bestGap = gap
                best = line
            }
            if (gap >= margin - 0.04) break
        }
        return best
    }

    /** Найбільша ділянка, де до всього щонайменше margin, обведена по краю. */
    private fun around(far: FloatArray, w: Int, h: Int, margin: Double, x0: Double, z0: Double, floorY: Double): List<Vec>? {
        val free = BooleanArray(w * h) { far[it] >= margin / STEP }

        // найбільший суцільний шматок
        val mark = IntArray(w * h)
        var best = 0
        var bestSize = 0
        var id = 0
        val queue = IntArray(w * h)
        for (s in free.indices) {
            if (!free[s] || mark[s] != 0) continue
            id++
            var head = 0
            var tail = 0
            queue[tail++] = s
            mark[s] = id
            while (head < tail) {
                val i = queue[head++]
                val x = i % w
                for (j in intArrayOf(if (x > 0) i - 1 else -1, if (x < w - 1) i + 1 else -1, i - w, i + w)) {
                    if (j < 0 || j >= free.size || !free[j] || mark[j] != 0) continue
                    mark[j] = id
                    queue[tail++] = j
                }
            }
            if (tail > bestSize) {
                bestSize = tail
                best = id
            }
        }
        if (bestSize * STEP * STEP < 0.25) return null
        val line = border(mark, w, h, best).map { Vec(x0 + (it % w + 0.5) * STEP, floorY, z0 + (it / w + 0.5) * STEP) }
        if (line.size < 8) return null
        // замкнену лінію спрощуємо двома половинами: від найдальших одна від одної точок
        val a = 0
        val b = line.indices.maxByOrNull { line[it].floorDistance(line[a]) } ?: return null
        var tolerance = 0.08
        while (true) {
            val out = Loop.simplify(line.subList(a, b + 1), tolerance).dropLast(1) + Loop.simplify(line.subList(b, line.size) + line[a], tolerance).dropLast(1)
            if (out.size <= 16 || tolerance > 0.5) return if (out.size < 3 || Loop.crosses(out)) null else out
            tolerance *= 1.3
        }
    }

    /** Відстань до найближчого «так», у клітинках: два проходи. */
    private fun distance(w: Int, h: Int, from: (Int) -> Boolean): FloatArray {
        val d = FloatArray(w * h) { if (from(it)) 0f else 1e6f }
        val s = sqrt(2f)
        fun take(i: Int, x: Int, z: Int, c: Float) {
            // край картинки - теж стіна
            val v = if (x < 0 || z < 0 || x >= w || z >= h) 0f else d[z * w + x]
            if (v + c < d[i]) d[i] = v + c
        }
        for (z in 0 until h) for (x in 0 until w) {
            val i = z * w + x
            take(i, x - 1, z, 1f)
            take(i, x, z - 1, 1f)
            take(i, x - 1, z - 1, s)
            take(i, x + 1, z - 1, s)
        }
        for (z in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = z * w + x
            take(i, x + 1, z, 1f)
            take(i, x, z + 1, 1f)
            take(i, x + 1, z + 1, s)
            take(i, x - 1, z + 1, s)
        }
        return d
    }

    private fun grow(a: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val d = distance(w, h) { a[it] }
        // край картинки distance вважає стіною; там підлоги все одно нема
        return BooleanArray(a.size) { i -> d[i] <= r && i % w in r until w - r && i / w in r until h - r }
    }

    private fun shrink(a: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val d = distance(w, h) { !a[it] }
        return BooleanArray(a.size) { d[it] > r }
    }

    /** Обхід краю плями по колу. */
    private fun border(mark: IntArray, w: Int, h: Int, id: Int): List<Int> {
        val start = mark.indexOfFirst { it == id }
        val dx = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)
        val dz = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
        val out = ArrayList<Int>()
        var at = start
        var from = 6                                         // прийшли згори: вище й лівіше нічого нема
        do {
            out += at
            var moved = false
            for (k in 1..8) {
                val q = (from + k) % 8
                val x = at % w + dx[q]
                val z = at / w + dz[q]
                if (x !in 0 until w || z !in 0 until h || mark[z * w + x] != id) continue
                at = z * w + x
                from = (q + 4) % 8
                moved = true
                break
            }
            if (!moved) break
        } while (at != start && out.size < mark.size)
        return out
    }
}
