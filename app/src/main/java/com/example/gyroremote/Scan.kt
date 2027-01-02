package com.example.gyroremote

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Як координати ARCore лягають на карту: копія для інших потоків. */
class MapFrame(val yaw: Double, val shift: Vec, val scale: Double = 1.0) {
    fun toMap(world: Vec) = (world * scale).turned(yaw) + shift
    fun turn(direction: Vec) = direction.turned(yaw)
}

/**
 * 3D-сітка кімнати з дрібних квадратиків. Простір поділено на кубики (типово 5 см), рівні ряди
 * яких повернуто вздовж стін. Карта глибини каже, де поверхня і куди вона дивиться, а ще - де
 * точно порожньо: звідти привиди прибираються.
 *
 * Площини ARCore - лише здогад: він любить продовжувати їх у порожнечу. Тому їхні квадратики
 * сірі, доки глибина їх не підтвердить. На телефоні без глибини віримо площинам і точкам (Dots).
 *
 * Без Android, щоб перевіряти тестом. Працює лише в одному потоці.
 */
class Scan(size: Double = 0.05) {
    /** Десять видів: повна назва, коротка і колір. */
    enum class Kind(val title: String, val short: String, val color: Int) {
        FLOOR("підлога", "підлога", 0xFF2EE6A6.toInt()),
        LOW("низьке: диван, ліжко, стілець", "низьке", 0xFFB6F23C.toInt()),
        TABLE("стіл, тумба", "стіл", 0xFFFFE04A.toInt()),
        HIGH("високе: полиця, верх шафи", "високе", 0xFF45D4FF.toInt()),
        WALL("стіна, двері, висока шафа", "стіна", 0xFFB57BFF.toInt()),
        SIDE("бік меблів, низька стінка", "бік", 0xFFFF6EC7.toInt()),
        ROUND("кругле: ваза, стовп, відро", "кругле", 0xFFFF9226.toInt()),
        SLOPE("похиле: спинка, пандус", "похиле", 0xFF4A7DFF.toInt()),
        UNEVEN("нерівне: штори, рослини, одяг", "нерівне", 0xFFE5484D.toInt()),
        UNKNOWN("невідоме: мало бачив, проскануй ще", "невідоме", 0xFFAEB6C0.toInt())
    }

    /** Рівна поверхня: багатокутник у координатах карти. */
    class Face(val upright: Boolean, val normal: Vec, val edge: List<Vec>) {
        val center = edge.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b } * (1.0 / edge.size)

        // осі на самій поверхні, щоб сітка лежала рівно
        private val axes = sides(normal)
        val u = axes.first
        val v = axes.second
        val flatEdge = edge.map { (it - center).dot(u) to (it - center).dot(v) }

        val area: Double
            get() {
                var s = 0.0
                for (i in flatEdge.indices) {
                    val a = flatEdge[i]
                    val b = flatEdge[(i + 1) % flatEdge.size]
                    s += a.first * b.second - b.first * a.second
                }
                return abs(s) / 2
            }

        fun off(p: Vec) = abs((p - center).dot(normal))

        fun covers(p: Vec, margin: Double = 0.0): Boolean {
            val x = (p - center).dot(u)
            val y = (p - center).dot(v)
            return inside(x, y) || margin > 0 && (inside(x + margin, y) || inside(x - margin, y) || inside(x, y + margin) || inside(x, y - margin))
        }

        fun inside(x: Double, y: Double): Boolean {
            var c = false
            var j = flatEdge.size - 1
            for (i in flatEdge.indices) {
                val (xi, yi) = flatEdge[i]
                val (xj, yj) = flatEdge[j]
                if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) c = !c
                j = i
            }
            return c
        }
    }

    companion object {
        const val MAX_CELLS = 160_000
        const val MIN_HITS = 5
        const val MIN_FRAMES = 3
        const val FAR = 3.3
        const val SURE = 110                        // з 255: цій точці глибини віримо
        const val WAVE = 0.026f                     // хвиля штори більша, похибка стіни менша
        const val TALL = 1.3                        // вертикальне, що сягає вище, - стіна
        private const val OFFSET = 1 shl 20
        private const val OLD = 0x474E3031          // "GN01": версії 3.0 і 3.1, кубики 10 см
        private const val MAGIC = 0x474E3033        // "GN03"
        private const val DX = 1L shl 42
        private const val DY = 1L shl 21
        private const val DZ = 1L
        private val STEP = longArrayOf(DX, DY, DZ)
        private val KINDS = Kind.values()

        private fun key(x: Int, y: Int, z: Int) =
            ((x + OFFSET).toLong() shl 42) or ((y + OFFSET).toLong() shl 21) or (z + OFFSET).toLong()

        /** Дві сторони квадратика, який дивиться в цей бік: перша завжди горизонтальна. */
        fun sides(n: Vec): Pair<Vec, Vec> {
            val flat = sqrt(n.x * n.x + n.z * n.z)
            val all = sqrt(flat * flat + n.y * n.y)
            if (all < 1e-9 || flat < 0.02 * all) return Vec(1.0, 0.0, 0.0) to Vec(0.0, 0.0, 1.0)
            val u = Vec(n.z / flat, 0.0, -n.x / flat)
            return u to Vec(n.y * u.z / all, (n.z * u.x - n.x * u.z) / all, -n.y * u.x / all)
        }
    }

    /** Кубики в пласких масивах: їх десятки тисяч, окремі об'єкти були б заповільні. */
    private class Store {
        var n = 0
        var key = LongArray(2048)
        var at = FloatArray(2048 * 3)                // середина побаченого
        var dir = FloatArray(2048 * 3)               // середній напрямок; коротший за 1, якщо напрямки різні
        var hits = IntArray(2048)
        var frames = IntArray(2048)
        var last = IntArray(2048)
        var free = IntArray(2048)                    // скільки разів дивились крізь нього
        private var slots = IntArray(8192)

        private fun slot(k: Long): Int {
            val h = k * -7046029254386353131L
            return ((h xor (h ushr 32)).toInt() and Int.MAX_VALUE) and (slots.size - 1)
        }

        fun find(k: Long): Int {
            var s = slot(k)
            while (true) {
                val i = slots[s]
                if (i == 0) return -1
                if (key[i - 1] == k) return i - 1
                s = (s + 1) and (slots.size - 1)
            }
        }

        /** Номер кубика; якщо його не було - створює. -1 - місця більше нема. */
        fun open(k: Long): Int {
            val i = find(k)
            if (i >= 0) return i
            if (n >= MAX_CELLS) return -1
            if (n == key.size) {
                val m = n * 2
                key = key.copyOf(m)
                at = at.copyOf(m * 3)
                dir = dir.copyOf(m * 3)
                hits = hits.copyOf(m)
                frames = frames.copyOf(m)
                last = last.copyOf(m)
                free = free.copyOf(m)
            }
            key[n] = k
            for (c in 0..2) {
                at[n * 3 + c] = 0f
                dir[n * 3 + c] = 0f
            }
            hits[n] = 0
            frames[n] = 0
            last[n] = -1
            free[n] = 0
            n++
            if (n * 2 > slots.size) {
                slots = IntArray(slots.size * 2)
                index()
            } else seat(n - 1)
            return n - 1
        }

        private fun seat(i: Int) {
            var s = slot(key[i])
            while (slots[s] != 0) s = (s + 1) and (slots.size - 1)
            slots[s] = i + 1
        }

        private fun index() {
            slots.fill(0)
            for (i in 0 until n) seat(i)
        }

        inline fun removeIf(bad: (Int) -> Boolean) {
            var m = 0
            for (i in 0 until n) {
                if (bad(i)) continue
                if (m != i) {
                    key[m] = key[i]
                    for (c in 0..2) {
                        at[m * 3 + c] = at[i * 3 + c]
                        dir[m * 3 + c] = dir[i * 3 + c]
                    }
                    hits[m] = hits[i]
                    frames[m] = frames[i]
                    last[m] = last[i]
                    free[m] = free[i]
                }
                m++
            }
            if (m != n) {
                n = m
                index()
            }
        }

        fun clear() {
            n = 0
            slots.fill(0)
        }
    }

    var size = size
        private set

    /** На скільки повернути карту, щоб стіни стали вздовж рядів кубиків. */
    private var turn = 0.0
    private var turnedAt = 0
    val faces = ArrayList<Face>()
    private var cells = Store()                              // координати вже повернуті на turn
    private var guess = Store()                              // квадратики площин: здогад ARCore
    private val kept = ArrayList<Dots.Patch>()               // латки з точок, прочитані з файлу
    private val dots = Dots()
    private val probes = ArrayList<Probe>()                  // сюди прикладали мітку-щуп
    private var frame = 0
    private var pass = 0
    private var withDepth = false
    private var linesChanged = false

    /** Лінії, які намалювала людина, і наскільки рівняти квадратики вздовж ліній, 0..1. */
    private var drawn = listOf<Edge>()
    var share = 0.0

    /** Наскільки рівняти підлогу й прибирати з неї дрібні нерівності, 0..1. */
    var floorShare = 0.0

    /** Чи шукати лінії в самій сітці; hidden - знайдені лінії, які людина стерла. */
    var findLines = true
    var hidden = listOf<Edge>()

    /** Висота рівних стін, які виростають із намальованих ліній; 0 - не ростуть. */
    var wallHigh = 0.0

    /** Показувати нема чого: ні скану, ні стін із ліній. */
    val nothing get() = empty && (wallHigh <= 0 || drawn.none { it.drawn && !it.upright })

    private fun built(t: Tiles, floor: Double) = if (wallHigh <= 0) t else Walls.grow(t, drawn, size, floor, wallHigh, turn)

    /** Які види показувати; null - усі. */
    var only: Set<Kind>? = null

    /** Бік меблів і кругле теж стіна: робот у них так само впирається. */
    var oneWall = false

    /** Висота підлоги в останній сітці. */
    var floorY: Double? = null
        private set

    fun setLines(all: List<Edge>) {
        drawn = all
        linesChanged = true
    }

    val empty get() = faces.isEmpty() && cells.n == 0 && probes.isEmpty() && kept.isEmpty() && dots.empty

    fun clear() {
        faces.clear()
        cells.clear()
        guess.clear()
        kept.clear()
        dots.clear()
        probes.clear()
        frame = 0
        turn = 0.0
        turnedAt = 0
        withDepth = false
    }

    private fun index(v: Double) = floor(v / size).toInt()
    private fun keyOf(x: Double, y: Double, z: Double) = key(index(x), index(y), index(z))

    // ==================== Збираємо ====================

    /** Додає рівні поверхні, які бачить ARCore. Більша заступає меншу на тому самому місці. */
    fun addFaces(found: List<Face>) {
        for (f in found) {
            if (f.area < 0.15) continue
            val same = faces.filter { o ->
                o.upright == f.upright && abs(o.normal.dot(f.normal)) > 0.96 && (f.off(o.center) < 0.12 || o.off(f.center) < 0.12) &&
                    (f.covers(o.center, 0.2) || o.covers(f.center, 0.2))
            }
            if (same.any { it.area > f.area * 1.15 }) continue
            faces.removeAll(same.toSet())
            faces += f
        }
    }

    /** Приклали мітку-щуп: поверхня тут точно така. */
    fun addProbe(p: Probe) {
        // на те саме місце переставили - нове точніше
        probes.removeAll { (it.at - p.at).length < 0.12 && it.normal.dot(p.normal) > 0.9 }
        probes += p
    }

    /** Додає 3D-точки ARCore: x, y, z підряд у світі ARCore; eye - де камера. */
    fun addDots(ids: IntArray, xyz: FloatArray, eye: Vec, map: MapFrame) = dots.add(ids, xyz, map.toMap(eye), map)

    /**
     * Додає один знімок глибини. depth - міліметри, confidence - 0..255;
     * fx, fy, cx, cy - камера в пікселях знімка, pose - де вона була.
     */
    fun addDepth(
        w: Int, h: Int, depth: ShortArray, confidence: ByteArray?, fx: Double, fy: Double, cx: Double, cy: Double,
        pose: CameraPose, map: MapFrame
    ) {
        frame++
        withDepth = true
        // осі знімка (праворуч, униз, уперед) і місце камери в координатах кубиків
        val r = map.turn(pose.direction(Vec(1.0, 0.0, 0.0))).turned(turn)
        val d = map.turn(pose.direction(Vec(0.0, 1.0, 0.0))).turned(turn)
        val f = map.turn(pose.direction(Vec(0.0, 0.0, 1.0))).turned(turn)
        val t = map.toMap(pose.point(Vec(0.0, 0.0, 0.0))).turned(turn)
        fun range(i: Int): Double =
            if (confidence != null && (confidence[i].toInt() and 0xFF) < SURE) 0.0 else (depth[i].toInt() and 0xFFFF) / 1000.0 * map.scale

        val step = if (size < 0.08) 1 else 2
        for (v in 2 until h - 2 step step) for (u in 2 until w - 2 step step) {
            val i = v * w + u
            val z = range(i)
            if (z < 0.25 || z > FAR) continue
            val zl = range(i - 2)
            val zr = range(i + 2)
            val zu = range(i - 2 * w)
            val zd = range(i + 2 * w)
            if (zl <= 0 || zr <= 0 || zu <= 0 || zd <= 0) continue
            // сусідні точки мають бути на тій самій поверхні, а не на предметі за нею
            val limit = 0.07 * z
            if (abs(zl - z) > limit || abs(zr - z) > limit || abs(zu - z) > limit || abs(zd - z) > limit) continue
            val kx = (u - cx) / fx
            val ky = (v - cy) / fy
            // уздовж рядка й стовпчика знімка
            val ax = (u + 2 - cx) / fx * zr - (u - 2 - cx) / fx * zl
            val ay = ky * (zr - zl)
            val az = zr - zl
            val bx = kx * (zd - zu)
            val by = (v + 2 - cy) / fy * zd - (v - 2 - cy) / fy * zu
            val bz = zd - zu
            var nx = ay * bz - az * by
            var ny = az * bx - ax * bz
            var nz = ax * by - ay * bx
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len < 1e-9) continue
            // поверхня дивиться на камеру
            val s = (if (nx * kx + ny * ky + nz > 0) -1 else 1) / len
            nx *= s
            ny *= s
            nz *= s
            // майже вздовж погляду глибина бреше найбільше
            if (abs(nx * kx + ny * ky + nz) < 0.12 * sqrt(kx * kx + ky * ky + 1)) continue
            val px = kx * z
            val py = ky * z
            put(
                r.x * px + d.x * py + f.x * z + t.x, r.y * px + d.y * py + f.y * z + t.y, r.z * px + d.z * py + f.z * z + t.z,
                r.x * nx + d.x * ny + f.x * nz, r.y * nx + d.y * ny + f.y * nz, r.z * nx + d.z * ny + f.z * nz
            )
        }
        look(cells, false, w, h, depth, confidence, fx, fy, cx, cy, r, d, f, t)
        look(guess, true, w, h, depth, confidence, fx, fy, cx, cy, r, d, f, t)
        // крізь це дивились не раз: там порожньо, або річ уже забрали
        cells.removeIf { cells.free[it] >= 3 && cells.free[it] * 2 > cells.frames[it] }
    }

    private fun put(x: Double, y: Double, z: Double, nx: Double, ny: Double, nz: Double) {
        val i = cells.open(keyOf(x, y, z))
        if (i < 0) return
        val c = cells
        // нове важить щонайменше 1/60: сітка поволі виправляється
        val w = 1f / min(++c.hits[i], 60)
        c.at[i * 3] += (x.toFloat() - c.at[i * 3]) * w
        c.at[i * 3 + 1] += (y.toFloat() - c.at[i * 3 + 1]) * w
        c.at[i * 3 + 2] += (z.toFloat() - c.at[i * 3 + 2]) * w
        c.dir[i * 3] += (nx.toFloat() - c.dir[i * 3]) * w
        c.dir[i * 3 + 1] += (ny.toFloat() - c.dir[i * 3 + 1]) * w
        c.dir[i * 3 + 2] += (nz.toFloat() - c.dir[i * 3 + 2]) * w
        if (c.last[i] != frame) {
            c.last[i] = frame
            if (c.frames[i] < 24) c.frames[i]++
        }
    }

    /** Порівнює кубики зі знімком: чи поверхня справді там, чи крізь кубик видно далі. */
    private fun look(
        s: Store, guessed: Boolean, w: Int, h: Int, depth: ShortArray, confidence: ByteArray?,
        fx: Double, fy: Double, cx: Double, cy: Double, r: Vec, d: Vec, f: Vec, t: Vec
    ) {
        for (i in 0 until s.n) {
            val x = s.at[i * 3] - t.x
            val y = s.at[i * 3 + 1] - t.y
            val z = s.at[i * 3 + 2] - t.z
            val far = x * f.x + y * f.y + z * f.z
            if (far < 0.3 || far > 3.5) continue
            val u = ((x * r.x + y * r.y + z * r.z) / far * fx + cx).roundToInt()
            val v = ((x * d.x + y * d.y + z * d.z) / far * fy + cy).roundToInt()
            if (u < 2 || v < 2 || u >= w - 2 || v >= h - 2) continue
            val slack = 0.07 + 0.04 * far
            var through = 0
            var same = false
            // край предмета за один піксель не ловиться: дивимось на п'ять точок
            for (o in 0..4) {
                val k = (v + (if (o == 1) -2 else if (o == 2) 2 else 0)) * w + u + (if (o == 3) -2 else if (o == 4) 2 else 0)
                val seen = (depth[k].toInt() and 0xFFFF) / 1000.0
                val sure = if (confidence == null) 255 else confidence[k].toInt() and 0xFF
                if (seen > far + slack && sure >= SURE) through++
                if (o == 0 && abs(seen - far) <= (if (guessed) 0.05 + 0.02 * far else slack) && sure >= 40) same = true
            }
            if (through == 5) {
                if (s.free[i] < 50) s.free[i]++
            } else if (same) {
                if (guessed) s.hits[i]++ else if (s.free[i] > 0) s.free[i]--
            }
        }
    }

    // ==================== Ряди вздовж стін ====================

    /** Кут стіни без різниці між чотирма боками кімнати, 0..90 градусів. */
    private fun fold(a: Double): Double = ((a % (PI / 2)) + PI / 2) % (PI / 2)

    /** Повертає кубики вздовж стін, коли стін видно вже досить. */
    private fun settle() {
        if (cells.n < turnedAt * 2 && !linesChanged) return
        linesChanged = false
        val bins = DoubleArray(45)
        fun vote(azimuth: Double, weight: Double) {
            bins[(fold(azimuth) / (PI / 2) * 45).toInt().coerceIn(0, 44)] += weight
        }
        for (i in 0 until cells.n) {
            val x = cells.dir[i * 3].toDouble()
            val z = cells.dir[i * 3 + 2].toDouble()
            if (cells.frames[i] >= MIN_FRAMES && abs(cells.dir[i * 3 + 1]) < 0.25 && x * x + z * z > 0.7) vote(atan2(x, z), 1.0)
        }
        for (g in faces) if (g.upright) vote(g.normal.azimuth + turn, g.area * 100)
        // намальоване людиною важливіше: ряди стануть паралельно до її ліній
        for (e in drawn) if (!e.upright && !e.curve) vote(e.along.azimuth + turn, e.length * 1e5)
        if (bins.sum() < 250) return
        val best = bins.indices.maxByOrNull { bins[it] * 2 + bins[(it + 1) % 45] + bins[(it + 44) % 45] } ?: return
        // точніше, ніж два градуси: середнє з трьох сусідніх
        var sum = 0.0
        var all = 1e-9
        for (o in -1..1) {
            val b = bins[(best + o + 45) % 45]
            sum += b * (best + o + 0.5)
            all += b
        }
        var off = sum / all * (PI / 2) / 45
        if (off > PI / 4) off -= PI / 2
        turnedAt = max(cells.n, 1500)
        if (abs(off) < Math.toRadians(1.0)) return
        turn -= off
        rebuild(size) { it.turned(-off) }
    }

    /** Розтягує весь скан разом із картою. Щілини, які від цього виникають, закриває сусідами. */
    fun stretch(s: Stretch) {
        fun move(v: Vec) = s.of(v.turned(-turn)).turned(turn)
        fun back(v: Vec) = s.back(v.turned(-turn)).turned(turn)
        val live = patches().map { Dots.Patch(it.round, s.of(it.at), it.normal) }
        kept.clear()
        dots.clear()
        kept += live
        faces.replaceAll { Face(it.upright, it.normal, it.edge.map { e -> s.of(e) }) }
        probes.replaceAll { Probe(s.of(it.at), it.normal) }
        cells = stretched(cells, ::move, ::back)
        guess = stretched(guess, ::move, ::back)
        linesChanged = true
    }

    private fun stretched(old: Store, move: (Vec) -> Vec, back: (Vec) -> Vec): Store {
        val new = Store()
        fun at(i: Int) = Vec(old.at[i * 3].toDouble(), old.at[i * 3 + 1].toDouble(), old.at[i * 3 + 2].toDouble())
        fun add(i: Int, p: Vec) {
            val j = new.open(keyOf(p.x, p.y, p.z))
            if (j < 0) return
            val a = new.hits[j]
            val b = old.hits[i]
            val k = if (a + b == 0) 1f else b.toFloat() / (a + b)
            val q = floatArrayOf(p.x.toFloat(), p.y.toFloat(), p.z.toFloat())
            val empty = new.last[j] == -1
            for (c in 0..2) {
                new.at[j * 3 + c] = if (empty) q[c] else new.at[j * 3 + c] + (q[c] - new.at[j * 3 + c]) * k
                new.dir[j * 3 + c] = if (empty) old.dir[i * 3 + c] else new.dir[j * 3 + c] + (old.dir[i * 3 + c] - new.dir[j * 3 + c]) * k
            }
            new.hits[j] = a + b
            new.frames[j] = max(new.frames[j], old.frames[i])
            new.free[j] = if (empty) old.free[i] else min(new.free[j], old.free[i])
            new.last[j] = 0
        }
        for (i in 0 until old.n) add(i, move(at(i)))
        // порожній кубик поруч, на місці якого раніше щось було, - щілина від розтягування
        for (i in 0 until old.n) {
            val p = move(at(i))
            val d = Vec(old.dir[i * 3].toDouble(), old.dir[i * 3 + 1].toDouble(), old.dir[i * 3 + 2].toDouble())
            val n = if (abs(d.y) >= abs(d.x) && abs(d.y) >= abs(d.z)) 1 else if (abs(d.x) >= abs(d.z)) 0 else 2
            val c = intArrayOf(index(p.x), index(p.y), index(p.z))
            for (a in -1..1) for (b in -1..1) {
                if (a == 0 && b == 0) continue
                val q = c.copyOf()
                q[(n + 1) % 3] += a
                q[(n + 2) % 3] += b
                val k = key(q[0], q[1], q[2])
                if ((-1..1).any { new.find(k + STEP[n] * it) >= 0 }) continue
                val mid = DoubleArray(3) { (q[it] + 0.5) * size }
                mid[n] = if (n == 0) p.x else if (n == 1) p.y else p.z
                val to = Vec(mid[0], mid[1], mid[2])
                val from = back(to)
                val w = keyOf(from.x, from.y, from.z)
                val o = intArrayOf(0, -1, 1).map { old.find(w + STEP[n] * it) }.firstOrNull { it >= 0 } ?: continue
                add(o, to)
            }
        }
        return new
    }

    /** Перекладає кубики в нові: після повороту або іншого розміру. */
    private fun rebuild(newSize: Double, move: (Vec) -> Vec) {
        val old = cells
        val from = size
        size = newSize
        cells = Store()
        // великий кубик ділимо на менші, щоб не було дірок
        val k = if (newSize < from * 0.99) ceil(from / newSize - 0.01).toInt() else 1
        for (i in 0 until old.n) {
            val at = move(Vec(old.at[i * 3].toDouble(), old.at[i * 3 + 1].toDouble(), old.at[i * 3 + 2].toDouble()))
            val n = move(Vec(old.dir[i * 3].toDouble(), old.dir[i * 3 + 1].toDouble(), old.dir[i * 3 + 2].toDouble()))
            patch(at, n, from, k, old.hits[i], old.frames[i])
        }
        // що ми вже знаємо про здогади, теж переносимо
        val g = guess
        guess = Store()
        for (i in 0 until g.n) {
            if (g.hits[i] == 0 && g.free[i] == 0) continue
            val at = move(Vec(g.at[i * 3].toDouble(), g.at[i * 3 + 1].toDouble(), g.at[i * 3 + 2].toDouble()))
            val n = move(Vec(g.dir[i * 3].toDouble(), g.dir[i * 3 + 1].toDouble(), g.dir[i * 3 + 2].toDouble()))
            val (u, v) = sides(n)
            for (a in 0 until k) for (b in 0 until k) {
                val p = if (k == 1) at else at + u * (((a + 0.5) / k - 0.5) * from) + v * (((b + 0.5) / k - 0.5) * from)
                val q = guess.open(keyOf(p.x, p.y, p.z))
                if (q < 0) return
                guess.hits[q] = max(guess.hits[q], g.hits[i])
                guess.free[q] = max(guess.free[q], g.free[i])
            }
        }
    }

    private fun patch(at: Vec, n: Vec, from: Double, k: Int, hits: Int, frames: Int) {
        val (u, v) = sides(n)
        for (a in 0 until k) for (b in 0 until k) {
            val p = if (k == 1) at else at + u * (((a + 0.5) / k - 0.5) * from) + v * (((b + 0.5) / k - 0.5) * from)
            val i = cells.open(keyOf(p.x, p.y, p.z))
            if (i < 0) return
            val c = cells
            val share = (hits.toDouble() / (hits + c.hits[i])).toFloat()
            val to = floatArrayOf(p.x.toFloat(), p.y.toFloat(), p.z.toFloat(), n.x.toFloat(), n.y.toFloat(), n.z.toFloat())
            for (q in 0..2) {
                c.at[i * 3 + q] += (to[q] - c.at[i * 3 + q]) * share
                c.dir[i * 3 + q] += (to[q + 3] - c.dir[i * 3 + q]) * share
            }
            c.hits[i] += hits
            c.frames[i] = max(c.frames[i], frames)
        }
    }

    /** Кілька певних квадратиків поруч: лише для перевірок. */
    internal fun sprinkle(at: Vec, normal: Vec, n: Int) {
        val (u, _) = sides(normal)
        for (k in 0 until n) patch((at + u * (k * size)).turned(turn), normal.turned(turn), size, 1, 20, 10)
    }

    /** Інший розмір квадратика, метри. */
    fun resize(newSize: Double) {
        if (abs(newSize - size) < 1e-6) return
        rebuild(newSize) { it }
        turnedAt = 0
    }

    // ==================== Розпізнаємо види ====================

    /** Готові квадратики в координатах карти. */
    class Tiles {
        var n = 0
        var at = FloatArray(3 * 1024)
        var dir = FloatArray(3 * 1024)
        var kind = ByteArray(1024)
        var half = FloatArray(1024)

        fun add(x: Double, y: Double, z: Double, nx: Double, ny: Double, nz: Double, k: Kind, h: Double) {
            if (n == kind.size) {
                at = at.copyOf(n * 6)
                dir = dir.copyOf(n * 6)
                kind = kind.copyOf(n * 2)
                half = half.copyOf(n * 2)
            }
            at[n * 3] = x.toFloat()
            at[n * 3 + 1] = y.toFloat()
            at[n * 3 + 2] = z.toFloat()
            dir[n * 3] = nx.toFloat()
            dir[n * 3 + 1] = ny.toFloat()
            dir[n * 3 + 2] = nz.toFloat()
            kind[n] = k.ordinal.toByte()
            half[n++] = h.toFloat()
        }

        fun place(i: Int) = Vec(at[i * 3].toDouble(), at[i * 3 + 1].toDouble(), at[i * 3 + 2].toDouble())
        fun kindOf(i: Int) = KINDS[kind[i].toInt()]
    }

    /** Найвища вертикальна точка в кожному стовпчику 10 на 10 см: так відрізняємо стіну від меблів. */
    private class Columns {
        private val flats = HashMap<Long, ArrayList<Float>>()

        /** Горизонтальна поверхня над підлогою: стільниця, сидіння. */
        fun addFlat(x: Double, y: Double, z: Double) {
            flats.getOrPut(key(x, z)) { ArrayList(2) } += y.toFloat()
        }

        fun height(x: Double, z: Double, floor: Double) = (top[key(x, z)]?.get(0) ?: -1e9f) - floor

        /** Чи починається за верхнім краєм рівна поверхня: тоді це бік меблів, а не стіна. */
        fun furniture(x: Double, z: Double, nx: Double, nz: Double): Boolean {
            val edge = top[key(x, z)]?.get(0) ?: return false
            for (k in 1..7) {
                val list = flats[key(x - nx * k * 0.05, z - nz * k * 0.05)] ?: continue
                if (list.any { abs(it - edge) < 0.2f }) return true
            }
            return false
        }

        private val top = HashMap<Long, FloatArray>()
        private fun key(x: Double, z: Double) = floor(x / 0.1).toLong() * 1_000_003L + floor(z / 0.1).toLong()
        fun add(x: Double, y: Double, z: Double) {
            val c = top.getOrPut(key(x, z)) { floatArrayOf(-1e9f, 0f) }
            c[0] = max(c[0], y.toFloat())
            c[1]++
        }

        fun tall(x: Double, z: Double, floor: Double, size: Double): Boolean {
            val c = top[key(x, z)] ?: return false
            return c[0] - floor > TALL && c[1] * size > TALL * 0.25
        }
    }

    fun tiles(): Tiles {
        settle()
        spreadFaces()
        val out = Tiles()
        val c = cells
        val n = c.n
        val reach = ceil(0.09 / size - 0.01).toInt()          // на стільки рядів гуляє похибка глибини
        val nx = FloatArray(n)
        val ny = FloatArray(n)
        val nz = FloatArray(n)
        val firm = FloatArray(n)
        val axis = ByteArray(n)
        val solid = BooleanArray(n)
        for (i in 0 until n) {
            val x = c.dir[i * 3]
            val y = c.dir[i * 3 + 1]
            val z = c.dir[i * 3 + 2]
            val len = max(1e-6f, sqrt(x * x + y * y + z * z))
            firm[i] = len
            nx[i] = x / len
            ny[i] = y / len
            nz[i] = z / len
            axis[i] = if (abs(y) >= abs(x) && abs(y) >= abs(z)) 1 else if (abs(x) >= abs(z)) 0 else 2
            solid[i] = c.hits[i] >= MIN_HITS && c.frames[i] >= MIN_FRAMES
        }

        // одна поверхня через похибку лягає в кілька рядів: лишаємо найнадійніший
        val shown = BooleanArray(n)
        for (i in 0 until n) {
            if (c.hits[i] < 3) continue
            val step = STEP[axis[i].toInt()]
            var best = true
            for (o in 1..reach) {
                for (side in 0..1) {
                    val j = c.find(c.key[i] + if (side == 0) step * o else -step * o)
                    if (j < 0 || nx[i] * nx[j] + ny[i] * ny[j] + nz[i] * nz[j] < 0.5f) continue
                    if (solid[j] && !solid[i] || solid[j] == solid[i] && (c.hits[j] > c.hits[i] || c.hits[j] == c.hits[i] && j < i)) best = false
                }
            }
            shown[i] = best
        }

        // згладжуємо напрямок і висоту за сусідами
        val sx = FloatArray(n)
        val sy = FloatArray(n)
        val sz = FloatArray(n)
        val level = FloatArray(n)
        val smooth = BooleanArray(n)
        for (i in 0 until n) {
            if (!shown[i]) continue
            val a = axis[i].toInt()
            var near = 0
            var beside = 0
            var same = 0
            var x = nx[i] * 2
            var y = ny[i] * 2
            var z = nz[i] * 2
            var sum = c.at[i * 3 + a] * 2
            var weight = 2f
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                if (dx == 0 && dy == 0 && dz == 0) continue
                val j = c.find(c.key[i] + dx * DX + dy * DY + dz * DZ)
                if (j < 0 || !solid[j]) continue
                near++
                val dot = nx[i] * nx[j] + ny[i] * ny[j] + nz[i] * nz[j]
                // для вертикального важать лише сусіди збоку: уздовж складки штора теж рівна
                if (a == 1 || (if (a == 0) dz else dx) != 0) {
                    beside++
                    if (dot > 0.82f) same++
                }
                if (dot > 0.5f) {
                    x += nx[j]
                    y += ny[j]
                    z += nz[j]
                }
                if (dot > 0.85f) {
                    sum += c.at[j * 3 + a]
                    weight++
                }
            }
            if (near < 2) {                                   // самотній квадратик у повітрі
                shown[i] = false
                continue
            }
            val len = max(1e-6f, sqrt(x * x + y * y + z * z))
            sx[i] = x / len
            sy[i] = y / len
            sz[i] = z / len
            level[i] = sum / weight
            smooth[i] = firm[i] > 0.62f && (beside < 3 || same > beside * 0.3) && (a == 1 || waves(i, a, axis, solid) < WAVE)
        }

        // мітка-щуп точніша за глибину: її поверхня заступає все, що ближче 7 см
        val sureFaces = Probes.faces(probes)
        for (f in sureFaces) {
            val c0 = f.center.turned(turn)
            val n0 = f.normal.turned(turn)
            for (i in 0 until n) {
                if (!shown[i] || abs(nx[i] * n0.x + ny[i] * n0.y + nz[i] * n0.z) < 0.6) continue
                val p = Vec(c.at[i * 3].toDouble(), c.at[i * 3 + 1].toDouble(), c.at[i * 3 + 2].toDouble())
                if (abs((p - c0).dot(n0)) < 0.07 && f.covers(p.turned(-turn))) shown[i] = false
            }
        }

        floorY = floorLevel(shown, solid, sy, level)
        val floor = floorY ?: 0.0
        val columns = Columns()
        for (i in 0 until n) if (shown[i] && solid[i] && abs(sy[i]) < 0.42f) {
            columns.add(c.at[i * 3].toDouble(), c.at[i * 3 + 1].toDouble(), c.at[i * 3 + 2].toDouble())
        }
        for (i in 0 until n) if (shown[i] && solid[i] && sy[i] > 0.85f && level[i] - floor > 0.15) {
            columns.addFlat(c.at[i * 3].toDouble(), level[i].toDouble(), c.at[i * 3 + 2].toDouble())
        }
        for (i in 0 until guess.n) if ((guess.hits[i] >= 2 || guess.frames[i] > 0) && abs(guess.dir[i * 3 + 1]) < 0.42f) {
            columns.add(guess.at[i * 3].toDouble(), guess.at[i * 3 + 1].toDouble(), guess.at[i * 3 + 2].toDouble())
        }

        val kind = ByteArray(n) { -1 }
        for (i in 0 until n) {
            if (!shown[i]) continue
            kind[i] = (if (!solid[i]) Kind.UNKNOWN else name(
                sx[i], sy[i], sz[i], c.at[i * 3].toDouble(), (if (axis[i].toInt() == 1) level[i] else c.at[i * 3 + 1]).toDouble(),
                c.at[i * 3 + 2].toDouble(), smooth[i], floor, columns
            )).ordinal.toByte()
        }
        findRound(kind, sx, sy, sz)
        calm(kind)
        calmFloor(kind, level, floor)
        ground.clear()
        dim.clear()

        for (i in 0 until n) {
            if (!shown[i]) continue
            val k = KINDS[kind[i].toInt()]
            val a = axis[i].toInt()
            val main = if (a == 0) sx[i] else if (a == 1) sy[i] else sz[i]
            if (floorY != null && a == 1 && main > 0 && (k == Kind.FLOOR || k == Kind.UNKNOWN && abs(level[i] - floor) < 0.1)) {
                (if (k == Kind.FLOOR) ground else dim) += under(c.key[i])
            } else if (k != Kind.ROUND && k != Kind.SLOPE && k != Kind.UNEVEN && abs(main) > 0.9f) {
                // рівне ставимо рівними рядами, як плитку
                row(out, c.key[i], a, level[i].toDouble(), if (main > 0) 1.0 else -1.0, k)
            } else tile(out, c.at[i * 3].toDouble(), c.at[i * 3 + 1].toDouble(), c.at[i * 3 + 2].toDouble(), sx[i].toDouble(), sy[i].toDouble(), sz[i].toDouble(), k, size * 0.47)
        }
        addGuesses(out, solid, nx, ny, nz, reach, floor, columns)
        layFloor(out, floor)
        addPatches(out, floor)
        return out
    }

    /**
     * Наскільки поверхня хвиляста вбік, м: відхилення від прямої лінії на 25 см. Міряємо ліворуч і
     * праворуч окремо й беремо менше: у кутку кімнати свій бік рівний, а штора хвиляста обабіч.
     */
    private fun waves(i: Int, a: Int, axis: ByteArray, solid: BooleanArray): Float {
        val wide = ceil(0.25 / size - 0.01).toInt()
        val left = bend(i, a, axis, solid, -wide, 0)
        val right = bend(i, a, axis, solid, 0, wide)
        return if (left < 0) max(0f, right) else if (right < 0) left else min(left, right)
    }

    /** -1 - замало видно. */
    private fun bend(i: Int, a: Int, axis: ByteArray, solid: BooleanArray, from: Int, to: Int): Float {
        val c = cells
        val side = if (a == 0) DZ else DX
        val t = if (a == 0) 2 else 0
        var n = 0
        var st = 0f
        var sh = 0f
        var tt = 0f
        var th = 0f
        var hh = 0f
        val t0 = c.at[i * 3 + t]
        val h0 = c.at[i * 3 + a]
        for (o in from..to) for (up in -1..1) {
            // найнадійніший кубик цього стовпчика серед кількох рядів
            var best = -1
            for (r in -2..2) {
                val j = c.find(c.key[i] + side * o + DY * up + STEP[a] * r)
                if (j >= 0 && solid[j] && axis[j].toInt() != 1 && (best < 0 || c.hits[j] > c.hits[best])) best = j
            }
            if (best < 0) continue
            val x = c.at[best * 3 + t] - t0
            val h = c.at[best * 3 + a] - h0
            n++
            st += x
            sh += h
            tt += x * x
            th += x * h
            hh += h * h
        }
        if (n < (to - from) * 3 / 2) return -1f
        val vt = tt - st * st / n
        val vh = hh - sh * sh / n
        val cov = th - st * sh / n
        return if (vt < 1e-6f) -1f else sqrt(max(0f, vh - cov * cov / vt) / n)
    }

    /** Стовпчики кубиків, де є підлога, і де лише здогадуємось. */
    private val ground = HashSet<Long>()
    private val dim = HashSet<Long>()
    private fun under(key: Long) = key and ((((1L shl 21) - 1) shl 21).inv())

    /** Квадратики на 10-20 см над підлогою серед самої підлоги - похибка глибини, а не речі. */
    private fun calmFloor(kind: ByteArray, level: FloatArray, floor: Double) {
        val c = cells
        val old = kind.copyOf()
        for (i in 0 until c.n) {
            if (old[i].toInt() != Kind.LOW.ordinal || level[i] - floor > 0.2) continue
            var flat = 0
            var all = 0
            for (dx in -2..2) for (dz in -2..2) {
                if (dx == 0 && dz == 0) continue
                var found = -1
                for (dy in 0 downTo -4) {
                    val j = c.find(c.key[i] + dx * DX + dy * DY + dz * DZ)
                    if (j >= 0 && old[j] >= 0 && (old[j].toInt() == Kind.FLOOR.ordinal || found < 0 && old[j].toInt() == Kind.LOW.ordinal)) found = old[j].toInt()
                }
                if (found < 0) continue
                all++
                if (found == Kind.FLOOR.ordinal) flat++
            }
            if (flat >= 4 && flat >= all * 0.35) kind[i] = Kind.FLOOR.ordinal.toByte()
        }
    }

    /** Підлогу кладемо рівно, на одній висоті, й закриваємо дрібні дірки. */
    private fun layFloor(out: Tiles, floor: Double) {
        fun near(k: Long): Int {
            var n = 0
            for (dx in -1..1) for (dz in -1..1) if ((dx != 0 || dz != 0) && (k + dx * DX + dz * DZ) in ground) n++
            return n
        }
        repeat(3) {
            val holes = HashSet<Long>()
            for (k in ground) for (dx in -1..1) for (dz in -1..1) {
                val q = k + dx * DX + dz * DZ
                if (q !in ground && near(q) >= 5) holes += q
            }
            ground += holes
        }
        for (k in ground) row(out, k, 1, floor, 1.0, Kind.FLOOR)
        for (k in dim) if (k !in ground) row(out, k, 1, floor, 1.0, Kind.UNKNOWN)
    }

    private fun tile(out: Tiles, x: Double, y: Double, z: Double, nx: Double, ny: Double, nz: Double, k: Kind, half: Double) {
        val p = Vec(x, y, z).turned(-turn)
        val d = Vec(nx, ny, nz).turned(-turn)
        out.add(p.x, p.y, p.z, d.x, d.y, d.z, k, half)
    }

    /** Плитка посередині свого кубика; уздовж осі a стоїть точно на поверхні. */
    private fun row(out: Tiles, key: Long, a: Int, level: Double, side: Double, k: Kind) {
        val mask = (1L shl 21) - 1
        val x = (((key shr 42) and mask) - OFFSET + 0.5) * size
        val y = (((key shr 21) and mask) - OFFSET + 0.5) * size
        val z = ((key and mask) - OFFSET + 0.5) * size
        when (a) {
            0 -> tile(out, level, y, z, side, 0.0, 0.0, k, size * 0.47)
            1 -> tile(out, x, level, z, 0.0, side, 0.0, k, size * 0.47)
            else -> tile(out, x, y, level, 0.0, 0.0, side, k, size * 0.47)
        }
    }

    /** Підлога - найнижча велика горизонтальна поверхня. */
    private fun floorLevel(shown: BooleanArray, solid: BooleanArray, up: FloatArray, level: FloatArray): Double? {
        val bins = HashMap<Int, DoubleArray>()
        fun vote(y: Double, area: Double) {
            val b = bins.getOrPut(floor(y / 0.05).toInt()) { DoubleArray(2) }
            b[0] += area
            b[1] += area * y
        }
        for (i in shown.indices) if (shown[i] && solid[i] && up[i] > 0.85f) vote(level[i].toDouble(), size * size)
        for (f in faces) if (!f.upright && f.normal.y > 0) vote(f.center.y, f.area * if (withDepth) 0.3 else 1.0)
        fun around(k: Int, c: Int) = (bins[k - 1]?.get(c) ?: 0.0) + (bins[k]?.get(c) ?: 0.0) + (bins[k + 1]?.get(c) ?: 0.0)
        val most = bins.keys.maxOfOrNull { around(it, 0) } ?: return null
        val best = bins.keys.filter { around(it, 0) > max(0.15, most * 0.25) }.minOrNull()
            ?: bins.keys.maxByOrNull { around(it, 0) } ?: return null
        // із сусідніх сходинок беремо найповнішу
        val k = (best..best + 2).maxByOrNull { around(it, 0) } ?: best
        return around(k, 1) / max(1e-9, around(k, 0))
    }

    private fun flatKind(height: Double) = when {
        height < 0.10 -> Kind.FLOOR
        height < 0.55 -> Kind.LOW
        height < 0.95 -> Kind.TABLE
        else -> Kind.HIGH
    }

    private fun name(
        nx: Float, ny: Float, nz: Float, x: Double, y: Double, z: Double, smooth: Boolean, floor: Double, columns: Columns
    ): Kind {
        if (ny > 0.85f) return flatKind(y - floor)
        if (ny < -0.85f) return Kind.HIGH                     // стеля або низ полиці
        if (abs(ny) > 0.42f) return if (smooth) Kind.SLOPE else Kind.UNEVEN
        if (!smooth) return Kind.UNEVEN
        // стовпчик міг потрапити на дірку: тоді питаємо обох сусідів уздовж поверхні
        fun tall(s: Int) = columns.tall(x + nz * s * 0.1, z - nx * s * 0.1, floor, size)
        if (tall(0) || tall(1) && tall(-1)) return Kind.WALL
        // стіну часто сканують лише до пояса: відрізняємо її від меблів за тим, що за краєм нічого нема
        if (columns.furniture(x, z, nx.toDouble(), nz.toDouble())) return Kind.SIDE
        return if (columns.height(x, z, floor) > 0.6) Kind.WALL else Kind.SIDE
    }

    /**
     * Кругле: сусідні квадратики дивляться з одного центра. Радіус 6-45 см, дуга щонайменше 80 градусів
     * без розривів: кут шафи повертає відразу на 90 градусів, а складка штори - то туди, то сюди.
     */
    private fun findRound(kind: ByteArray, sx: FloatArray, sy: FloatArray, sz: FloatArray) {
        val c = cells
        fun side(j: Int) = j >= 0 && kind[j] >= 0 && kind[j].toInt() != Kind.UNKNOWN.ordinal && abs(sy[j]) < 0.35f
        val round = BooleanArray(c.n)
        val wide = ceil(0.4 / size).toInt()
        for (i in 0 until c.n) {
            if (!side(i)) continue
            // швидка перевірка: чи поверхня взагалі випукла
            var bend = 0f
            var span = 0f
            for (dx in -2..2) for (dz in -2..2) {
                if (dx == 0 && dz == 0) continue
                val j = c.find(c.key[i] + dx * DX + dz * DZ)
                if (!side(j)) continue
                val px = c.at[j * 3] - c.at[i * 3]
                val pz = c.at[j * 3 + 2] - c.at[i * 3 + 2]
                bend += px * (sx[j] - sx[i]) + pz * (sz[j] - sz[i])
                span += px * px + pz * pz
            }
            if (span <= 0f || bend / span !in 1.5f..18f) continue

            val near = IntArray((2 * wide + 1) * (2 * wide + 1))
            var m = 0
            for (dx in -wide..wide) for (dz in -wide..wide) {
                val j = c.find(c.key[i] + dx * DX + dz * DZ)
                if (j != i && side(j)) near[m++] = j
            }
            var r = 0.0
            var good = 0
            var bad = 0
            val arc = BooleanArray(18)
            for (turnNo in 0..2) {
                var up = 0.0
                var down = 1e-9
                val limit = if (turnNo == 0) 0.9 else 2.2 * r
                good = 0
                bad = 0
                arc.fill(false)
                for (q in 0 until m) {
                    val j = near[q]
                    val px = (c.at[j * 3] - c.at[i * 3]).toDouble()
                    val pz = (c.at[j * 3 + 2] - c.at[i * 3 + 2]).toDouble()
                    if (px * px + pz * pz > limit * limit) continue
                    val qx = (sx[j] - sx[i]).toDouble()
                    val qz = (sz[j] - sz[i]).toDouble()
                    if (turnNo > 0) {
                        val ex = px - r * qx
                        val ez = pz - r * qz
                        if (sqrt(ex * ex + ez * ez) > 0.03 + 0.12 * r) {
                            bad++
                            continue
                        }
                        good++
                        val a = atan2((sx[i] * sz[j] - sz[i] * sx[j]).toDouble(), (sx[i] * sx[j] + sz[i] * sz[j]).toDouble())
                        arc[((a + PI) / (2 * PI) * 18).toInt().coerceIn(0, 17)] = true
                    }
                    if (qx * qx + qz * qz < 0.06) continue
                    up += px * qx + pz * qz
                    down += qx * qx + qz * qz
                }
                r = up / down
                if (r !in 0.05..0.48) break
            }
            if (r !in 0.05..0.48 || good < 6 || good < (good + bad) * 0.6) continue
            var run = 0
            var longest = 0
            for (q in 0 until 36) {
                run = if (arc[q % 18]) run + 1 else 0
                longest = max(longest, run)
            }
            round[i] = longest >= 4
        }
        // поодинокі влучання - випадковість
        for (i in 0 until c.n) if (round[i]) {
            var n = 0
            for (dx in -2..2) for (dy in -2..2) for (dz in -2..2) {
                val j = c.find(c.key[i] + dx * DX + dy * DY + dz * DZ)
                if (j >= 0 && j != i && round[j]) n++
            }
            if (n >= 6) kind[i] = Kind.ROUND.ordinal.toByte()
        }
    }

    /** Поодинокі квадратики чужого кольору перефарбовуємо в колір сусідів. */
    private fun calm(kind: ByteArray) {
        val c = cells
        val old = kind.copyOf()
        val count = IntArray(KINDS.size)
        for (i in 0 until c.n) {
            val k = old[i].toInt()
            if (k < Kind.WALL.ordinal || k == Kind.UNKNOWN.ordinal) continue
            val slope = k == Kind.SLOPE.ordinal
            val uneven = k == Kind.UNEVEN.ordinal
            val wide = if (slope || uneven) 2 else 1
            count.fill(0)
            var all = 0
            for (dx in -wide..wide) for (dy in -wide..wide) for (dz in -wide..wide) {
                val j = c.find(c.key[i] + dx * DX + dy * DY + dz * DZ)
                if (j < 0 || j == i || old[j] < 0 || old[j].toInt() == Kind.UNKNOWN.ordinal) continue
                count[old[j].toInt()]++
                all++
            }
            // вузька похила смужка в кожному кутку - це лише стик підлоги зі стіною
            if (all < 3 || count[k] >= all * if (uneven) 0.5 else if (slope) 0.4 else 0.2) continue
            val first = if (slope) 0 else Kind.WALL.ordinal
            val best = (first until Kind.UNKNOWN.ordinal).maxByOrNull { count[it] } ?: continue
            if (count[best] > 0) kind[i] = best.toByte()
        }
    }

    // ==================== Здогади ARCore ====================

    /** Розкладає площини ARCore на кубики; що вже підтверджено чи спростовано - пам'ятаємо. */
    private fun spreadFaces() {
        pass++
        val sure = Probes.faces(probes)
        guess.frames.fill(0)
        for (f in sure + faces) {
            val trusted = f in sure
            val close = if (trusted) emptyList() else sure.filter { abs(it.normal.dot(f.normal)) > 0.9 }
            val n = f.normal.turned(turn)
            val us = f.flatEdge.minOf { it.first }..f.flatEdge.maxOf { it.first }
            val vs = f.flatEdge.minOf { it.second }..f.flatEdge.maxOf { it.second }
            var a = us.start + size / 2
            while (a < us.endInclusive) {
                var b = vs.start + size / 2
                while (b < vs.endInclusive) {
                    if (f.inside(a, b)) {
                        val place = f.center + f.u * a + f.v * b
                        val p = place.turned(turn)
                        // біля щупа здогади ARCore не потрібні
                        val i = if (close.any { it.off(place) < 0.12 && it.covers(place) }) -1 else guess.open(keyOf(p.x, p.y, p.z))
                        if (i >= 0 && (trusted || guess.frames[i] == 0)) {
                            if (trusted) guess.frames[i] = 1
                            guess.last[i] = pass
                            guess.at[i * 3] = p.x.toFloat()
                            guess.at[i * 3 + 1] = p.y.toFloat()
                            guess.at[i * 3 + 2] = p.z.toFloat()
                            guess.dir[i * 3] = n.x.toFloat()
                            guess.dir[i * 3 + 1] = n.y.toFloat()
                            guess.dir[i * 3 + 2] = n.z.toFloat()
                        }
                    }
                    b += size
                }
                a += size
            }
        }
        guess.removeIf { guess.last[it] != pass }
    }

    private fun addGuesses(
        out: Tiles, solid: BooleanArray, nx: FloatArray, ny: FloatArray, nz: FloatArray, reach: Int, floor: Double, columns: Columns
    ) {
        val g = guess
        for (i in 0 until g.n) {
            val trusted = g.frames[i] > 0                    // поверхня від мітки-щупа
            // крізь неї видно: там порожньо
            if (g.free[i] >= (if (trusted) 6 else 2) && g.free[i] > g.hits[i] * if (trusted) 2 else 1) continue
            val x = g.dir[i * 3]
            val y = g.dir[i * 3 + 1]
            val z = g.dir[i * 3 + 2]
            val a = if (abs(y) >= abs(x) && abs(y) >= abs(z)) 1 else if (abs(x) >= abs(z)) 0 else 2
            var real = false
            var around = 0
            if (!trusted) for (o in -reach..reach) {
                val j = cells.find(g.key[i] + STEP[a] * o)
                if (j >= 0 && solid[j] && abs(nx[j] * x + ny[j] * y + nz[j] * z) > 0.5f) real = true
            }
            if (real) continue
            // маленьку дірку серед певних квадратиків закриваємо їхнім кольором
            for (p in -1..1) for (q in -1..1) {
                if (p == 0 && q == 0) continue
                val shift = when (a) {
                    0 -> p * DY + q * DZ
                    1 -> p * DX + q * DZ
                    else -> p * DX + q * DY
                }
                for (o in -1..1) {
                    val j = cells.find(g.key[i] + shift + STEP[a] * o)
                    if (j >= 0 && solid[j] && nx[j] * x + ny[j] * y + nz[j] * z > 0.8f) {
                        around++
                        break
                    }
                }
            }
            val px = g.at[i * 3].toDouble()
            val py = g.at[i * 3 + 1].toDouble()
            val pz = g.at[i * 3 + 2].toDouble()
            val k = if (withDepth && !trusted && g.hits[i] < 2 && around < 3) Kind.UNKNOWN else name(x, y, z, px, py, pz, true, floor, columns)
            val main = if (a == 0) x else if (a == 1) y else z
            if (floorY != null && a == 1 && main > 0.97f && abs(py - floor) < 0.1) (if (k == Kind.FLOOR) ground else dim) += under(g.key[i])
            else if (abs(main) > 0.97f) row(out, g.key[i], a, g.at[i * 3 + a].toDouble(), if (main > 0) 1.0 else -1.0, k)
            else tile(out, px, py, pz, x.toDouble(), y.toDouble(), z.toDouble(), k, size * 0.47)
        }
    }

    /** Латки з окремих точок: телефон без карти глибини. */
    private fun addPatches(out: Tiles, floor: Double) {
        for (p in patches()) {
            if (faces.any { it.off(p.at) < 0.09 && it.covers(p.at, 0.05) }) continue
            val k = if (p.round) Kind.ROUND else if (p.normal.y > 0.8) flatKind(p.at.y - floor) else if (p.at.y - floor > 1.0) Kind.WALL else Kind.SIDE
            out.add(p.at.x, p.at.y, p.at.z, p.normal.x, p.normal.y, p.normal.z, k, Dots.SIZE * 0.47)
        }
    }

    private fun patches(): List<Dots.Patch> {
        val fresh = dots.patches()
        if (kept.isEmpty()) return fresh
        fun id(p: Dots.Patch) = Triple(floor(p.at.x / Dots.SIZE), floor(p.at.y / Dots.SIZE), floor(p.at.z / Dots.SIZE))
        val taken = fresh.mapTo(HashSet()) { id(it) }
        return fresh + kept.filter { id(it) !in taken }
    }

    // ==================== Для малювання ====================

    /**
     * Готові дані для відеокарти: по 6 вершин на квадратик, 20 байтів кожна - місце (3 float),
     * куди дивиться (3 byte) і край u, колір (3 byte) і край v. areas - площа кожного виду, м².
     */
    class Mesh(
        val data: ByteBuffer, val vertices: Int, val center: Vec, val radius: Double, val areas: DoubleArray,
        val edges: List<Edge>, val floorY: Double?, val plan: Plan,
        /** Квадратики без рівняння: за ними звіряємо місце. */
        val raw: Tiles
    )

    /** Сітка згори: кольори 5 см на піксель, x0 і z0 - лівий верхній кут на карті. */
    class Plan(
        val colors: IntArray, val w: Int, val h: Int, val x0: Double, val z0: Double, val step: Double,
        /** Прямокутник без невідомого: під нього підганяємо масштаб карти. */
        val from: Vec, val to: Vec
    )

    private fun plan(t: Tiles): Plan {
        var x0 = 1e9
        var z0 = 1e9
        var x1 = -1e9
        var z1 = -1e9
        for (i in 0 until t.n) {
            x0 = min(x0, t.at[i * 3].toDouble())
            x1 = max(x1, t.at[i * 3].toDouble())
            z0 = min(z0, t.at[i * 3 + 2].toDouble())
            z1 = max(z1, t.at[i * 3 + 2].toDouble())
        }
        if (t.n == 0) return Plan(IntArray(1), 1, 1, 0.0, 0.0, 0.05, Vec(0.0, 0.0, 0.0), Vec(0.0, 0.0, 0.0))
        val xs = ArrayList<Double>()
        val zs = ArrayList<Double>()
        for (i in 0 until t.n) if (t.kindOf(i) != Kind.UNKNOWN) {
            xs += t.at[i * 3].toDouble()
            zs += t.at[i * 3 + 2].toDouble()
        }
        xs.sort()
        zs.sort()
        // крайні пів відсотка - випадкові квадратики
        fun low(a: List<Double>, d: Double) = a.getOrElse(a.size / 200) { d }
        fun high(a: List<Double>, d: Double) = a.getOrElse(a.size - 1 - a.size / 200) { d }
        // величезну карту малюємо грубіше, щоб картинка влізла в пам'ять
        val step = max(0.05, max(x1 - x0, z1 - z0) / 600)
        val w = ((x1 - x0) / step).toInt() + 1
        val h = ((z1 - z0) / step).toInt() + 1
        val out = IntArray(w * h)
        val rank = ByteArray(w * h)
        for (i in 0 until t.n) {
            val k = t.kindOf(i)
            // стіна видніша за підлогу під нею
            val r: Byte = if (k == Kind.UNKNOWN) 1 else if (k == Kind.FLOOR) 2 else if (abs(t.dir[i * 3 + 1]) > 0.85f) 3 else 4
            val reach = (t.half[i] / step).toInt()
            val px = ((t.at[i * 3] - x0) / step).toInt()
            val pz = ((t.at[i * 3 + 2] - z0) / step).toInt()
            for (x in px - reach..px + reach) for (z in pz - reach..pz + reach) {
                if (x !in 0 until w || z !in 0 until h || rank[z * w + x] >= r) continue
                rank[z * w + x] = r
                out[z * w + x] = (k.color and 0xFFFFFF) or (if (r >= 4) 0xFF000000.toInt() else 0x80000000.toInt())
            }
        }
        // ряди сітки стоять косо до пікселів плану: крихітні дірки закриваємо сусідом
        val full = out.copyOf()
        for (z in 1 until h - 1) for (x in 1 until w - 1) {
            if (out[z * w + x] != 0) continue
            var n = 0
            var best = -1
            for (dx in -1..1) for (dz in -1..1) {
                val j = (z + dz) * w + x + dx
                if (out[j] == 0) continue
                n++
                if (best < 0 || rank[j] < rank[best]) best = j
            }
            if (n >= 5) full[z * w + x] = out[best]
        }
        return Plan(full, w, h, x0, z0, step, Vec(low(xs, x0), 0.0, low(zs, z0)), Vec(high(xs, x1), 0.0, high(zs, z1)))
    }

    /** Сітка для екрана: квадратики вирівняно вздовж ліній на share. */
    fun mesh(): Mesh {
        val raw = tiles()
        val floor = floorY ?: drawn.firstOrNull { !it.upright }?.a?.y ?: return mesh(chosen(raw), drawn, raw)
        val whole = built(raw, floor)
        val found = if (floorY == null || !findLines) emptyList() else Edges.fromTiles(raw, size, floor, turn).filter { f -> hidden.none { Edges.same(it, f) } }
        val edges = Edges.together(drawn, found)
        val level = Edges.floor(Edges.align(raw, edges, share, size, floor), edges, floorShare, size, floor, turn)
        return mesh(chosen(built(level, floor)), edges, whole, floor)
    }

    /** Лишає вибрані види. Сам скан не міняється: їх завжди можна повернути. */
    private fun chosen(t: Tiles): Tiles {
        if (only == null && !oneWall) return t
        val out = Tiles()
        for (i in 0 until t.n) {
            var k = t.kindOf(i)
            if (oneWall && (k == Kind.SIDE || k == Kind.ROUND)) k = Kind.WALL
            if (only?.contains(k) == false) continue
            out.add(
                t.at[i * 3].toDouble(), t.at[i * 3 + 1].toDouble(), t.at[i * 3 + 2].toDouble(),
                t.dir[i * 3].toDouble(), t.dir[i * 3 + 1].toDouble(), t.dir[i * 3 + 2].toDouble(), k, t.half[i].toDouble()
            )
        }
        return out
    }

    /** Для периметра: сховані похиле й нерівне - це похибки, а сховані меблі однаково стоять на дорозі. */
    fun obstacles(): Tiles {
        val all = tiles().let { t -> (floorY ?: drawn.firstOrNull { !it.upright }?.a?.y)?.let { built(t, it) } ?: t }
        val keep = only ?: return all
        val out = Tiles()
        for (i in 0 until all.n) {
            val k = all.kindOf(i)
            if ((k == Kind.SLOPE || k == Kind.UNEVEN) && k !in keep) continue
            out.add(
                all.at[i * 3].toDouble(), all.at[i * 3 + 1].toDouble(), all.at[i * 3 + 2].toDouble(),
                all.dir[i * 3].toDouble(), all.dir[i * 3 + 1].toDouble(), all.dir[i * 3 + 2].toDouble(), k, all.half[i].toDouble()
            )
        }
        return out
    }

    /**
     * Стирає дрібне сміття: шматки не більші за most квадратиків, які ні до чого не торкаються.
     * За раз - частку part від усіх таких шматків, найменші спершу. Повертає, скільки стерто
     * і скільки ще лишилось.
     */
    fun dust(part: Double, most: Int): Pair<Int, Int> {
        val t = tiles()
        val at = LongArray(t.n)
        val where = HashMap<Long, ArrayList<Int>>()
        for (i in 0 until t.n) {
            val p = t.place(i).turned(turn)
            at[i] = keyOf(p.x, p.y, p.z)
            where.getOrPut(at[i]) { ArrayList(1) } += i
        }
        val seen = BooleanArray(t.n)
        val small = ArrayList<List<Int>>()
        for (s in 0 until t.n) {
            if (seen[s]) continue
            val dim = t.kindOf(s) == Kind.UNKNOWN            // сіре зі справжнім не зв'язує
            val piece = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            queue.addLast(s)
            seen[s] = true
            while (queue.isNotEmpty()) {
                val i = queue.removeFirst()
                piece += i
                for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) for (j in where[at[i] + dx * DX + dy * DY + dz * DZ] ?: continue) {
                    if (seen[j] || (t.kindOf(j) == Kind.UNKNOWN) != dim) continue
                    seen[j] = true
                    queue.addLast(j)
                }
            }
            if (piece.size <= most) small += piece
        }
        if (small.isEmpty()) return 0 to 0
        val n = ceil(small.size * part).toInt().coerceIn(1, small.size)
        val gone = HashSet<Long>()
        val reach = ceil(0.09 / size - 0.01).toInt() + 1
        for (piece in small.sortedBy { it.size }.take(n)) for (i in piece) {
            // разом із рядами, які сховались за цим квадратиком
            val d = Vec(t.dir[i * 3].toDouble(), t.dir[i * 3 + 1].toDouble(), t.dir[i * 3 + 2].toDouble()).turned(turn)
            val a = if (abs(d.y) >= abs(d.x) && abs(d.y) >= abs(d.z)) 1 else if (abs(d.x) >= abs(d.z)) 0 else 2
            for (o in -reach..reach) gone += at[i] + STEP[a] * o
        }
        cells.removeIf { cells.key[it] in gone }
        for (i in 0 until guess.n) if (guess.key[i] in gone) {
            guess.free[i] = 50
            guess.hits[i] = 0
        }
        kept.removeAll { p -> p.at.turned(turn).let { keyOf(it.x, it.y, it.z) } in gone }
        return n to small.size - n
    }

    fun mesh(t: Tiles, edges: List<Edge> = emptyList(), raw: Tiles = t, floor: Double? = floorY): Mesh {
        val data = ByteBuffer.allocateDirect(max(1, t.n) * 6 * 20).order(ByteOrder.nativeOrder())
        val areas = DoubleArray(KINDS.size)
        val low = doubleArrayOf(1e9, 1e9, 1e9)
        val high = doubleArrayOf(-1e9, -1e9, -1e9)
        for (i in 0 until t.n) {
            val k = t.kind[i].toInt()
            val h = t.half[i].toDouble()
            areas[k] += (h / 0.47) * (h / 0.47)
            if (k != Kind.UNKNOWN.ordinal) for (q in 0..2) {
                low[q] = min(low[q], t.at[i * 3 + q].toDouble())
                high[q] = max(high[q], t.at[i * 3 + q].toDouble())
            }
            val color = KINDS[k].color
            val x = t.dir[i * 3].toDouble()
            val y = t.dir[i * 3 + 1].toDouble()
            val z = t.dir[i * 3 + 2].toDouble()
            // ряди повернуто вздовж стін, тому й підлогу кладемо так само
            val (u, v) = if (abs(y) > 0.999) Vec(1.0, 0.0, 0.0).turned(-turn) to Vec(0.0, 0.0, 1.0).turned(-turn) else sides(Vec(x, y, z))
            for (corner in intArrayOf(0, 1, 2, 2, 1, 3)) {
                val a = if (corner and 1 == 0) -h else h
                val b = if (corner and 2 == 0) -h else h
                data.putFloat((t.at[i * 3] + u.x * a + v.x * b).toFloat())
                data.putFloat((t.at[i * 3 + 1] + u.y * a + v.y * b).toFloat())
                data.putFloat((t.at[i * 3 + 2] + u.z * a + v.z * b).toFloat())
                data.put((x * 127).toInt().toByte()).put((y * 127).toInt().toByte()).put((z * 127).toInt().toByte())
                data.put(if (corner and 1 == 0) 0 else 127)
                data.put((color shr 16).toByte()).put((color shr 8).toByte()).put(color.toByte())
                data.put(if (corner and 2 == 0) 0 else -1)
            }
        }
        data.position(0)
        if (low[0] > high[0]) for (q in 0..2) {
            low[q] = -1.0
            high[q] = 1.0
        }
        val a = Vec(low[0], low[1], low[2])
        val b = Vec(high[0], high[1], high[2])
        return Mesh(data, t.n * 6, (a + b) * 0.5, (b - a).length / 2, areas, edges, floor, plan(t), raw)
    }

    /** Усі виміри текстом: щоб надіслати на перевірку й точніше підібрати межі видів. */
    fun table(out: Appendable) {
        val c = cells
        out.append("size,$size,turn,$turn,cells,${c.n},faces,${faces.size},probes,${probes.size}\n")
        fun n(v: Float) = ((v * 1000).roundToInt() / 1000.0).toString()
        for (f in faces) out.append("face,${f.upright}," + (listOf(f.normal) + f.edge).joinToString(",") { "${n(it.x.toFloat())},${n(it.y.toFloat())},${n(it.z.toFloat())}" } + "\n")
        for (p in probes) out.append("probe,${n(p.at.x.toFloat())},${n(p.at.y.toFloat())},${n(p.at.z.toFloat())},${n(p.normal.x.toFloat())},${n(p.normal.y.toFloat())},${n(p.normal.z.toFloat())}\n")
        out.append("x,y,z,nx,ny,nz,hits,frames,free\n")
        for (i in 0 until c.n) {
            for (q in 0..2) out.append(n(c.at[i * 3 + q])).append(',')
            for (q in 0..2) out.append(n(c.dir[i * 3 + q])).append(',')
            out.append("${c.hits[i]},${c.frames[i]},${c.free[i]}\n")
        }
    }

    // ==================== Файл ====================

    fun write(to: OutputStream) {
        DataOutputStream(GZIPOutputStream(to).buffered()).use { o ->
            fun vec(v: Vec) {
                o.writeFloat(v.x.toFloat())
                o.writeFloat(v.y.toFloat())
                o.writeFloat(v.z.toFloat())
            }
            o.writeInt(MAGIC)
            o.writeDouble(size)
            o.writeDouble(turn)
            o.writeBoolean(withDepth)
            o.writeInt(faces.size)
            for (f in faces) {
                o.writeBoolean(f.upright)
                vec(f.normal)
                o.writeInt(f.edge.size)
                f.edge.forEach { vec(it) }
            }
            val c = cells
            val good = (0 until c.n).filter { c.hits[it] >= 3 }
            o.writeInt(good.size)
            for (i in good) {
                o.writeLong(c.key[i])
                for (q in 0..2) o.writeFloat(c.at[i * 3 + q])
                for (q in 0..2) o.writeByte((c.dir[i * 3 + q] * 127).toInt())
                o.writeByte(min(127, c.hits[i]))
                o.writeByte(c.frames[i])
            }
            // здогади, які глибина вже підтвердила чи спростувала
            val g = guess
            val told = (0 until g.n).filter { g.hits[it] > 0 || g.free[it] > 0 }
            o.writeInt(told.size)
            for (i in told) {
                o.writeLong(g.key[i])
                for (q in 0..2) o.writeFloat(g.at[i * 3 + q])
                for (q in 0..2) o.writeByte((g.dir[i * 3 + q] * 127).toInt())
                o.writeByte(min(127, g.hits[i]))
                o.writeByte(min(127, g.free[i]))
            }
            o.writeInt(probes.size)
            for (p in probes) {
                vec(p.at)
                vec(p.normal)
            }
            val patches = patches()
            o.writeInt(patches.size)
            for (p in patches) {
                o.writeBoolean(p.round)
                vec(p.at)
                vec(p.normal)
            }
        }
    }

    /** false - файл зіпсований; тоді сітка порожня. Розмір квадратика лишається вибраний. */
    fun read(from: InputStream): Boolean {
        val wanted = size
        clear()
        try {
            DataInputStream(GZIPInputStream(from).buffered()).use { i ->
                when (i.readInt()) {
                    OLD -> readOld(i)
                    MAGIC -> readNew(i)
                    else -> throw IOException()
                }
            }
            frame = 1
            if (abs(size - wanted) > 1e-6) resize(wanted)
            return true
        } catch (_: Exception) {
            clear()
            size = wanted
            return false
        }
    }

    private fun DataInputStream.vec() = Vec(readFloat().toDouble(), readFloat().toDouble(), readFloat().toDouble())
    private fun DataInputStream.count(most: Int): Int = readInt().also { if (it !in 0..most) throw IOException() }

    private fun readFace(i: DataInputStream, upright: Boolean) {
        val normal = i.vec()
        val n = i.count(10_000)
        if (n < 3) throw IOException()
        faces += Face(upright, normal, List(n) { i.vec() })
    }

    private fun readNew(i: DataInputStream) {
        size = i.readDouble().also { if (it !in 0.01..0.5) throw IOException() }
        turn = i.readDouble()
        withDepth = i.readBoolean()
        repeat(i.count(10_000)) { readFace(i, i.readBoolean()) }
        repeat(i.count(MAX_CELLS)) {
            val c = cells.open(i.readLong())
            for (q in 0..2) cells.at[c * 3 + q] = i.readFloat()
            for (q in 0..2) cells.dir[c * 3 + q] = i.readByte() / 127f
            cells.hits[c] = i.readByte().toInt()
            cells.frames[c] = i.readByte().toInt()
        }
        turnedAt = cells.n
        repeat(i.count(MAX_CELLS)) {
            val g = guess.open(i.readLong())
            for (q in 0..2) guess.at[g * 3 + q] = i.readFloat()
            for (q in 0..2) guess.dir[g * 3 + q] = i.readByte() / 127f
            guess.hits[g] = i.readByte().toInt()
            guess.free[g] = i.readByte().toInt()
        }
        repeat(i.count(10_000)) { probes += Probe(i.vec(), i.vec()) }
        repeat(i.count(MAX_CELLS)) { kept += Dots.Patch(i.readBoolean(), i.vec(), i.vec()) }
    }

    /** Файл версій 3.0-3.1: кубики 10 см ділимо на дрібніші. */
    private fun readOld(i: DataInputStream) {
        repeat(i.count(10_000)) { readFace(i, i.readByte().toInt() == 1) }
        val k = max(1, (0.10 / size).roundToInt())
        repeat(i.count(MAX_CELLS)) {
            patch(i.vec(), i.vec(), 0.10, k, MIN_HITS, MIN_FRAMES)
            withDepth = true
        }
        repeat(i.count(MAX_CELLS)) {
            val round = i.readByte().toInt() == 2
            kept += Dots.Patch(round, i.vec(), i.vec())
        }
    }
}

/** Відстань між двома знімками глибини, щоб не додавати той самий вид сотню разів. */
fun movedEnough(a: Vec?, b: Vec, turnA: Double, turnB: Double) =
    a == null || sqrt((b - a).dot(b - a)) > 0.03 || abs(wrapAngle(turnA - turnB)) > 0.03
