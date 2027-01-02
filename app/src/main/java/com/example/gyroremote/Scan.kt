package com.example.gyroremote

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Як координати ARCore лягають на карту: копія для інших потоків. */
class MapFrame(private val yaw: Double, private val shift: Vec) {
    fun toMap(world: Vec) = world.turned(yaw) + shift
    fun turn(direction: Vec) = direction.turned(yaw)
}

/**
 * 3D-сітка кімнати. Великі рівні поверхні (підлога, стіни) - це площини, решта предметів -
 * клітинки 10 см. Три види: горизонтальне, вертикальне, кругле.
 * Клітинки беремо з карти глибини, а на телефоні без неї - з окремих 3D-точок (Dots).
 * Без Android, щоб перевіряти тестом. Працює лише в одному потоці.
 */
class Scan {
    enum class Kind { FLAT, WALL, ROUND }

    /** Рівна поверхня: багатокутник у координатах карти. */
    class Face(val kind: Kind, val normal: Vec, val edge: List<Vec>) {
        val center = edge.fold(Vec(0.0, 0.0, 0.0)) { a, b -> a + b } * (1.0 / edge.size)

        // осі на самій поверхні, щоб сітка лежала рівно
        val u: Vec = if (kind == Kind.FLAT) Vec(1.0, 0.0, 0.0) else Vec(normal.z, 0.0, -normal.x).let { it * (1 / max(1e-9, it.length)) }
        val v: Vec = if (kind == Kind.FLAT) Vec(0.0, 0.0, 1.0) else Vec(0.0, 1.0, 0.0)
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

        private fun inside(x: Double, y: Double): Boolean {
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

    /** Клітинка з предметом: середина побаченого, куди дивиться поверхня, скільки разів бачили. */
    class Cell(val x: Int, val y: Int, val z: Int) {
        var sum = Vec(0.0, 0.0, 0.0)
        var normal = Vec(0.0, 0.0, 0.0)
        var hits = 0
        var frames = 0
        var lastFrame = -1
        var kind = Kind.WALL
        val middle get() = sum * (1.0 / max(1, hits))

        companion object {
            /** Готова клітинка з відомим видом. */
            fun of(middle: Vec, normal: Vec, kind: Kind) =
                Cell(floor(middle.x / SIZE).toInt(), floor(middle.y / SIZE).toInt(), floor(middle.z / SIZE).toInt()).apply {
                    sum = middle
                    this.normal = normal
                    hits = 1
                    this.kind = kind
                }
        }
    }

    companion object {
        const val SIZE = 0.10
        const val MAX_CELLS = 40_000
        const val MIN_HITS = 5
        const val MIN_FRAMES = 2
        const val FAR = 3.2
        private const val OFFSET = 1 shl 20
        private const val MAGIC = 0x474E3031               // "GN01"

        private fun key(x: Int, y: Int, z: Int) =
            ((x + OFFSET).toLong() shl 42) or ((y + OFFSET).toLong() shl 21) or (z + OFFSET).toLong()
    }

    val faces = ArrayList<Face>()
    private val cells = HashMap<Long, Cell>()
    private val kept = ArrayList<Cell>()                     // клітинки з точок, прочитані з файлу
    private val dots = Dots()
    private var frame = 0

    val empty get() = faces.isEmpty() && cells.isEmpty() && kept.isEmpty() && dots.empty

    fun clear() {
        faces.clear()
        cells.clear()
        kept.clear()
        dots.clear()
        frame = 0
    }

    /** Додає рівні поверхні, які бачить ARCore. Більша заступає меншу на тому самому місці. */
    fun addFaces(found: List<Face>) {
        for (f in found) {
            if (f.area < 0.15) continue
            val same = faces.filter { o ->
                o.kind == f.kind && abs(o.normal.dot(f.normal)) > 0.96 && (f.off(o.center) < 0.12 || o.off(f.center) < 0.12) &&
                    (f.covers(o.center, 0.2) || o.covers(f.center, 0.2))
            }
            if (same.any { it.area > f.area * 1.15 }) continue
            faces.removeAll(same.toSet())
            faces += f
        }
    }

    /**
     * Додає один знімок глибини. depth - міліметри, confidence - 0..255;
     * fx, fy, cx, cy - камера в пікселях знімка, pose - де вона була.
     */
    fun addDepth(
        w: Int, h: Int, depth: ShortArray, confidence: ByteArray?, fx: Double, fy: Double, cx: Double, cy: Double,
        pose: CameraPose, map: MapFrame
    ) {
        frame++
        fun range(u: Int, v: Int): Double {
            val i = v * w + u
            if (confidence != null && (confidence[i].toInt() and 0xFF) < 110) return 0.0
            return (depth[i].toInt() and 0xFFFF) / 1000.0
        }

        fun place(u: Int, v: Int, z: Double) = Vec((u - cx) / fx * z, (v - cy) / fy * z, z)
        val step = 2
        for (v in 0 until h - 3 step step) for (u in 0 until w - 3 step step) {
            val z = range(u, v)
            if (z < 0.25 || z > FAR) continue
            val zu = range(u + 3, v)
            val zv = range(u, v + 3)
            // сусідні точки мають бути на тій самій поверхні, а не на предметі за нею
            if (zu <= 0 || zv <= 0 || abs(zu - z) > 0.06 * z || abs(zv - z) > 0.06 * z) continue
            val p = place(u, v, z)
            val a = place(u + 3, v, zu) - p
            val b = place(u, v + 3, zv) - p
            var n = Vec(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)
            if (n.length < 1e-9) continue
            n = n * (1 / n.length)
            if (n.dot(p) > 0) n = n * -1.0                  // поверхня дивиться на камеру
            put(map.toMap(pose.point(p)), map.turn(pose.direction(n)))
        }
    }

    /** Додає 3D-точки ARCore: x, y, z підряд у світі ARCore; eye - де камера. */
    fun addDots(ids: IntArray, xyz: FloatArray, eye: Vec, map: MapFrame) = dots.add(ids, xyz, map.toMap(eye), map)

    private fun put(p: Vec, n: Vec) {
        val x = floor(p.x / SIZE).toInt()
        val y = floor(p.y / SIZE).toInt()
        val z = floor(p.z / SIZE).toInt()
        val k = key(x, y, z)
        val c = cells[k] ?: if (cells.size >= MAX_CELLS) return else Cell(x, y, z).also { cells[k] = it }
        c.sum += p
        c.normal += n
        c.hits++
        if (c.lastFrame != frame) {
            c.lastFrame = frame
            c.frames++
        }
    }

    /** Клітинки, яким можна вірити, без тих, що вже лежать на площинах; кожній визначено вид. */
    fun solid(): List<Cell> {
        val good = cells.values.filter { it.hits >= MIN_HITS && it.frames >= MIN_FRAMES }
        // куди дивляться стіни кімнати: зазвичай два напрямки під прямим кутом
        val turns = DoubleArray(18)
        for (c in good) {
            val n = unit(c.normal)
            if (abs(n.y) < 0.4) turns[((fold(n.azimuth) / (PI / 2)) * 18).toInt().coerceIn(0, 17)] += c.hits.toDouble()
        }
        for (f in faces) if (f.kind == Kind.WALL) turns[((fold(f.normal.azimuth) / (PI / 2)) * 18).toInt().coerceIn(0, 17)] += f.area * 300
        val best = turns.indices.maxByOrNull { turns[it] + 0.5 * (turns[(it + 1) % 18] + turns[(it + 17) % 18]) } ?: 0
        val axis = (best + 0.5) / 18 * (PI / 2)
        fun slanted(c: Cell): Boolean {
            val d = abs(fold(unit(c.normal).azimuth) - axis)
            return min(d, PI / 2 - d) > Math.toRadians(20.0)
        }

        val upright = HashMap<Long, Boolean>()               // вертикальні клітинки: чи косо стоять
        for (c in good) if (abs(unit(c.normal).y) < 0.75) upright[key(c.x, c.y, c.z)] = slanted(c)
        for (c in good) {
            val slant = upright[key(c.x, c.y, c.z)]
            if (slant == null) {
                c.kind = Kind.FLAT
                continue
            }
            // довкола круглого поверхня дивиться в різні боки, довкола стіни - в один
            var all = 0
            var odd = 0
            for (dx in -2..2) for (dy in -2..2) for (dz in -2..2) upright[key(c.x + dx, c.y + dy, c.z + dz)]?.let {
                all++
                if (it) odd++
            }
            c.kind = if (odd >= 3 && odd >= all * 0.3) Kind.ROUND else Kind.WALL
        }
        return (good + rough()).filter { c -> val m = c.middle; faces.none { it.off(m) < 0.09 && it.covers(m, 0.05) } }
    }

    /** Клітинки з точок: нові й ті, що були у файлі. */
    private fun rough(): List<Cell> {
        val fresh = dots.cells()
        if (kept.isEmpty()) return fresh
        val taken = fresh.mapTo(HashSet()) { key(it.x, it.y, it.z) }
        return fresh + kept.filter { key(it.x, it.y, it.z) !in taken }
    }

    private fun unit(v: Vec) = v * (1 / max(1e-9, v.length))

    /** Кут стіни без різниці між чотирма боками кімнати. */
    private fun fold(a: Double): Double = ((a % (PI / 2)) + PI / 2) % (PI / 2)

    /** Скільки вже відскановано, квадратних метрів: підлога й столи, стіни, кругле. */
    fun summary(s: List<Cell> = solid()): Triple<Double, Double, Double> {
        fun part(k: Kind) = faces.filter { it.kind == k }.sumOf { it.area } + s.count { it.kind == k } * SIZE * SIZE
        return Triple(part(Kind.FLAT), part(Kind.WALL), part(Kind.ROUND))
    }

    // ==================== Лінії для малювання ====================

    /** Кінці ліній і трикутники кожного виду: місце x, y, z і куди дивиться поверхня nx, ny, nz; у координатах карти. */
    class Mesh(val lines: Map<Kind, FloatArray>, val fills: Map<Kind, FloatArray>, val center: Vec, val radius: Double)

    fun mesh(cells: List<Cell> = solid()): Mesh {
        val lines = Kind.values().associateWith { Floats() }
        val fills = Kind.values().associateWith { Floats() }
        var low = Vec(1e9, 1e9, 1e9)
        var high = Vec(-1e9, -1e9, -1e9)
        fun grow(p: Vec) {
            low = Vec(min(low.x, p.x), min(low.y, p.y), min(low.z, p.z))
            high = Vec(max(high.x, p.x), max(high.y, p.y), max(high.z, p.z))
        }
        for (f in faces) {
            f.edge.forEach { grow(it) }
            grid(f, lines.getValue(f.kind))
            val fill = fills.getValue(f.kind)
            for (i in f.edge.indices) fill.add(f.normal, f.center, f.edge[i], f.edge[(i + 1) % f.edge.size])
        }
        for (c in cells) {
            val m = c.middle
            grow(m)
            val n = unit(c.normal)
            val (u, v) = when (c.kind) {
                Kind.FLAT -> Vec(1.0, 0.0, 0.0) to Vec(0.0, 0.0, 1.0)
                else -> Vec(cos(n.azimuth), 0.0, -sin(n.azimuth)) to Vec(0.0, 1.0, 0.0)
            }
            val h = SIZE * 0.48
            val a = m - u * h - v * h
            val b = m + u * h - v * h
            val d = m - u * h + v * h
            val e = m + u * h + v * h
            lines.getValue(c.kind).add(n, a, b, b, e, e, d, d, a)
            fills.getValue(c.kind).add(n, a, b, e, a, e, d)
        }
        if (low.x > high.x) {
            low = Vec(-1.0, 0.0, -1.0)
            high = Vec(1.0, 1.0, 1.0)
        }
        return Mesh(
            lines.mapValues { it.value.done() }, fills.mapValues { it.value.done() },
            (low + high) * 0.5, (high - low).length / 2
        )
    }

    /** Рівна сітка через кожні 25 см, обрізана по краю поверхні. */
    private fun grid(f: Face, out: Floats) {
        val e = f.flatEdge
        for (i in e.indices) out.add(f.normal, f.edge[i], f.edge[(i + 1) % e.size])
        for (along in 0..1) {
            fun main(p: Pair<Double, Double>) = if (along == 0) p.first else p.second
            fun other(p: Pair<Double, Double>) = if (along == 0) p.second else p.first
            // лінії прив'язані до карти, а не до краю, щоб сусідні поверхні мали спільну сітку
            val origin = f.center.dot(if (along == 0) f.u else f.v)
            var s = kotlin.math.ceil((e.minOf { main(it) } + origin) / 0.25) * 0.25 - origin
            val end = e.maxOf { main(it) }
            while (s < end) {
                val cuts = ArrayList<Double>()
                for (i in e.indices) {
                    val a = e[i]
                    val b = e[(i + 1) % e.size]
                    if ((main(a) > s) != (main(b) > s)) cuts += other(a) + (other(b) - other(a)) * (s - main(a)) / (main(b) - main(a))
                }
                cuts.sort()
                for (k in 0 until cuts.size - 1 step 2) {
                    val p = if (along == 0) f.center + f.u * s + f.v * cuts[k] else f.center + f.u * cuts[k] + f.v * s
                    val q = if (along == 0) f.center + f.u * s + f.v * cuts[k + 1] else f.center + f.u * cuts[k + 1] + f.v * s
                    out.add(f.normal, p, q)
                }
                s += 0.25
            }
        }
    }

    private class Floats {
        private var data = FloatArray(1024)
        private var n = 0
        fun add(normal: Vec, vararg p: Vec) {
            if (n + p.size * 6 > data.size) data = data.copyOf(max(data.size * 2, n + p.size * 6))
            for (v in p) {
                data[n++] = v.x.toFloat()
                data[n++] = v.y.toFloat()
                data[n++] = v.z.toFloat()
                data[n++] = normal.x.toFloat()
                data[n++] = normal.y.toFloat()
                data[n++] = normal.z.toFloat()
            }
        }

        fun done() = data.copyOf(n)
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
            o.writeInt(faces.size)
            for (f in faces) {
                o.writeByte(f.kind.ordinal)
                vec(f.normal)
                o.writeInt(f.edge.size)
                f.edge.forEach { vec(it) }
            }
            val good = cells.values.filter { it.hits >= MIN_HITS && it.frames >= MIN_FRAMES }
            o.writeInt(good.size)
            for (c in good) {
                vec(c.middle)
                vec(unit(c.normal))
            }
            val rough = rough()
            o.writeInt(rough.size)
            for (c in rough) {
                o.writeByte(c.kind.ordinal)
                vec(c.middle)
                vec(unit(c.normal))
            }
        }
    }

    /** false - файл зіпсований; тоді сітка порожня. */
    fun read(from: InputStream): Boolean {
        clear()
        try {
            DataInputStream(GZIPInputStream(from).buffered()).use { i ->
                fun vec() = Vec(i.readFloat().toDouble(), i.readFloat().toDouble(), i.readFloat().toDouble())
                if (i.readInt() != MAGIC) throw IOException()
                val nf = i.readInt()
                if (nf !in 0..10_000) throw IOException()
                repeat(nf) {
                    val kind = Kind.values()[i.readByte().toInt().coerceIn(0, 2)]
                    val normal = vec()
                    val n = i.readInt()
                    if (n !in 3..10_000) throw IOException()
                    faces += Face(kind, normal, List(n) { vec() })
                }
                val nc = i.readInt()
                if (nc !in 0..MAX_CELLS) throw IOException()
                repeat(nc) {
                    val m = vec()
                    val n = vec()
                    // відновлюємо клітинку так, ніби її вже надійно бачили
                    repeat(MIN_HITS) { k ->
                        frame = k
                        put(m, n)
                    }
                }
                frame = MIN_HITS
                val nr = i.readInt()
                if (nr !in 0..MAX_CELLS) throw IOException()
                repeat(nr) {
                    val kind = Kind.values()[i.readByte().toInt().coerceIn(0, 2)]
                    kept += Cell.of(vec(), vec(), kind)
                }
            }
            return true
        } catch (_: Exception) {
            clear()
            return false
        }
    }
}

/** Відстань між двома знімками глибини, щоб не додавати той самий вид сотню разів. */
fun movedEnough(a: Vec?, b: Vec, turnA: Double, turnB: Double) =
    a == null || sqrt((b - a).dot(b - a)) > 0.03 || abs(wrapAngle(turnA - turnB)) > 0.03
