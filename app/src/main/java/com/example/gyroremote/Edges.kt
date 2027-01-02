package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Лінія кімнати в координатах карти: край підлоги (лежить на підлозі) або вертикальний кут.
 * inward - горизонтально туди, звідки на неї дивляться: з цього боку підлога, за лінією стіна.
 */
class Edge(
    var a: Vec, var b: Vec, val upright: Boolean, var inward: Vec = Vec(0.0, 0.0, 0.0), val drawn: Boolean = true,
    /** Шматочок дуги: сусідні не зливаємо в одну пряму. */
    val curve: Boolean = false
) {
    val length get() = (b - a).length

    /** Напрямок краю підлоги на плані. */
    val along: Vec get() = Vec(b.x - a.x, 0.0, b.z - a.z).let { it * (1 / max(1e-9, it.length)) }

    fun copy() = Edge(a, b, upright, inward, drawn, curve)
}

/** Лінії кімнати: з малюнка людини, з самої сітки, і рівняння квадратиків уздовж них. */
object Edges {
    private fun flat(v: Vec) = Vec(v.x, 0.0, v.z)

    // ==================== Малюємо ====================

    /**
     * Додає намальовану лінію: близькі кінці зводить в один кут, продовження стіни зливає.
     * Повертає лінію, яка вийшла; null - надто коротка.
     */
    fun add(all: MutableList<Edge>, e: Edge, found: List<Edge> = emptyList()): Edge? {
        if (e.upright) {
            // кут стоїть там, де сходяться краї підлоги: пальцем глибину вгадати важко
            val corner = (all + found).filter { !it.upright }.flatMap { listOf(it.a, it.b) } + found.filter { it.upright }.map { it.a }
            corner.minByOrNull { flat(it - e.a).length }?.takeIf { flat(it - e.a).length < 0.15 }?.let {
                e.a = Vec(it.x, e.a.y, it.z)
                e.b = Vec(it.x, e.b.y, it.z)
            }
            // на тому самому місці - перемалювали
            all.removeAll { it.upright && flat(it.a - e.a).length < 0.12 }
            all += e
            return e
        }
        val same = all.firstOrNull { o ->
            !o.upright && !o.curve && abs(o.along.dot(e.along)) > cos(Math.toRadians(8.0)) && listOf(e.a, e.b).all { p -> abs(side(o, p)) < 0.15 } &&
                run {
                    val s = listOf(e.a, e.b).map { (it - o.a).dot(o.along) }
                    s.max() > -0.2 && s.min() < flat(o.b - o.a).length + 0.2
                }
        }
        if (same != null) {
            val ends = listOf(same.a, same.b, e.a, e.b).sortedBy { (it - same.a).dot(same.along) }
            same.a = ends.first()
            same.b = ends.last()
            return same
        }
        val corners = all.filter { !it.upright }.flatMap { listOf(it.a, it.b) } + all.filter { it.upright }.map { it.a }
        fun snap(p: Vec) = corners.minByOrNull { flat(it - p).length }?.takeIf { flat(it - p).length < 0.15 }?.let { Vec(it.x, p.y, it.z) } ?: p
        e.a = snap(e.a)
        e.b = snap(e.b)
        if (flat(e.b - e.a).length < 0.1) return null
        all += e
        return e
    }

    /** Відстань від лінії на плані, зі знаком. */
    private fun side(e: Edge, p: Vec): Double {
        val u = e.along
        return (p.x - e.a.x) * u.z - (p.z - e.a.z) * u.x
    }

    // ==================== Лінії з самої сітки ====================

    private class Run(val axis: Int, val sign: Int, val t0: Double, val t1: Double, val at0: Double, val at1: Double, val low: Double, val high: Double) {
        var from = t0
        var to = t1
        fun level(t: Double) = if (t1 - t0 < 1e-6) at0 else at0 + (at1 - at0) * (t - t0) / (t1 - t0)
    }

    /** Знаходить стіни й боки меблів у сітці: де вони стоять на підлозі і де сходяться кутом. */
    fun fromTiles(t: Scan.Tiles, size: Double, floorY: Double, turn: Double): List<Edge> {
        val runs = ArrayList<Run>()
        for (axis in intArrayOf(0, 2)) for (sign in intArrayOf(-1, 1)) {
            val level = ArrayList<Double>()
            val along = ArrayList<Double>()
            val high = ArrayList<Double>()
            for (i in 0 until t.n) {
                val k = t.kindOf(i)
                if (k != Scan.Kind.WALL && k != Scan.Kind.SIDE) continue
                val d = Vec(t.dir[i * 3].toDouble(), 0.0, t.dir[i * 3 + 2].toDouble()).turned(turn)
                if ((if (axis == 0) d.x else d.z) * sign < 0.95) continue
                val p = t.place(i).turned(turn)
                level += if (axis == 0) p.x else p.z
                along += if (axis == 0) p.z else p.x
                high += p.y
            }
            collect(level, along, high, size, floorY, axis, sign, runs)
        }
        val corners = ArrayList<Edge>()
        for (p in runs) if (p.axis == 0) for (q in runs) if (q.axis == 2) {
            val x = p.level((p.t0 + p.t1) / 2)
            val z = q.level((q.t0 + q.t1) / 2)
            val endP = if (abs(p.t0 - z) < abs(p.t1 - z)) p.t0 else p.t1
            val endQ = if (abs(q.t0 - x) < abs(q.t1 - x)) q.t0 else q.t1
            if (abs(endP - z) > 0.2 || abs(endQ - x) > 0.2) continue
            // справжній перетин, і обидві стіни доводимо до нього
            val zz = q.level(x)
            val xx = p.level(zz)
            if (endP == p.t0) p.from = zz else p.to = zz
            if (endQ == q.t0) q.from = xx else q.to = xx
            val top = min(p.high, q.high)
            val low = max(floorY, min(p.low, q.low).let { if (it - floorY < 0.35) floorY else it })
            if (top - low > 0.3) corners += Edge(Vec(xx, low, zz).turned(-turn), Vec(xx, top, zz).turned(-turn), true, Vec(p.sign.toDouble(), 0.0, q.sign.toDouble()).let { it * (1 / it.length) }.turned(-turn), false)
        }
        return runs.filter { it.low - floorY < 0.35 && it.to - it.from > 0.3 }.map { r ->
            fun at(s: Double) = (if (r.axis == 0) Vec(r.level(s), floorY, s) else Vec(s, floorY, r.level(s))).turned(-turn)
            Edge(at(r.from), at(r.to), false, (if (r.axis == 0) Vec(r.sign.toDouble(), 0.0, 0.0) else Vec(0.0, 0.0, r.sign.toDouble())).turned(-turn), false)
        } + corners
    }

    private fun collect(
        level: List<Double>, along: List<Double>, high: List<Double>, size: Double, floorY: Double, axis: Int, sign: Int, runs: MutableList<Run>
    ) {
        val left = level.indices.toMutableList()
        val need = (0.12 / (size * size)).toInt()
        while (left.size > need) {
            val bins = left.groupingBy { floor(level[it] / 0.05).toInt() }.eachCount()
            fun around(k: Int) = (bins[k - 1] ?: 0) + (bins[k] ?: 0) + (bins[k + 1] ?: 0)
            val best = bins.keys.maxByOrNull { around(it) * 1000L + (bins[it] ?: 0) } ?: return
            if (around(best) < need) return
            val mine = left.filter { floor(level[it] / 0.05).toInt() in best - 1..best + 1 }
            left.removeAll(mine.toSet())
            // стовпчики по 5 см уздовж стіни
            val columns = mine.groupBy { floor(along[it] / 0.05).toInt() }.filter { it.value.size * size * size / 0.05 > 0.15 }.toSortedMap()
            var run = ArrayList<Int>()
            var last = Int.MIN_VALUE / 2
            fun close() {
                if (run.isNotEmpty()) {
                    val first = along[run.minByOrNull { along[it] }!!]
                    val end = along[run.maxByOrNull { along[it] }!!]
                    if (end - first > 0.28) {
                        // пряма за всіма квадратиками: стіна може стояти трохи косо
                        val m = run.sumOf { along[it] } / run.size
                        val l = run.sumOf { level[it] } / run.size
                        val tt = run.sumOf { (along[it] - m) * (along[it] - m) }
                        val k = (run.sumOf { (along[it] - m) * (level[it] - l) } / max(1e-9, tt)).coerceIn(-0.06, 0.06)
                        val ys = run.map { high[it] }.sorted()
                        runs += Run(axis, sign, first, end, l + k * (first - m), l + k * (end - m), ys[ys.size / 50], ys[ys.size - 1 - ys.size / 50])
                    }
                }
                run = ArrayList()
            }
            for ((c, list) in columns) {
                if (c - last > 5) close()
                run.addAll(list)
                last = c
            }
            close()
        }
    }

    /** Намальовані лінії головні: свої лінії сітки поруч із ними не потрібні. */
    fun together(drawn: List<Edge>, found: List<Edge>): List<Edge> = drawn + found.filter { f -> drawn.none { same(it, f) } }

    /** Чи це та сама лінія кімнати: поруч і в тому самому напрямку. */
    fun same(d: Edge, f: Edge): Boolean =
        if (d.upright != f.upright) false
        else if (d.upright) flat(d.a - f.a).length < 0.3
        else abs(d.along.dot(f.along)) > 0.94 && abs(side(d, (f.a + f.b) * 0.5)) < 0.3 &&
            ((f.a + f.b) * 0.5 - d.a).dot(d.along) in -0.3..flat(d.b - d.a).length + 0.3

    // ==================== Рівняємо квадратики ====================

    /**
     * Підсуває квадратики до ліній і ставить паралельно до них. share: 0 - як наскановано,
     * 1 - точно на лінії. Сама сітка не міняється, тож завжди можна повернути як було.
     */
    fun align(t: Scan.Tiles, edges: List<Edge>, share: Double, size: Double, floorY: Double): Scan.Tiles {
        if (share <= 0.0 || edges.isEmpty()) return t
        val out = Scan.Tiles()
        val taken = HashSet<Long>()
        val lines = edges.filter { !it.upright && flat(it.b - it.a).length > 0.1 }
        val posts = edges.filter { it.upright }
        // до якої лінії підсунути кожен квадратик стіни; ряди вздовж лінії починаємо там, де вони вже стоять
        val near0 = IntArray(t.n) { -1 }
        val waves = Array(lines.size * 2) { DoubleArray(2) }
        fun place(i: Int) = t.place(i)
        fun dir(i: Int) = Vec(t.dir[i * 3].toDouble(), t.dir[i * 3 + 1].toDouble(), t.dir[i * 3 + 2].toDouble())
        fun face(e: Edge, d: Vec) = if (Vec(e.along.z, 0.0, -e.along.x).dot(d) >= 0) 0 else 1
        for (i in 0 until t.n) {
            val k = t.kindOf(i)
            val d = dir(i)
            if (abs(d.y) > 0.85 || k == Scan.Kind.ROUND) continue
            // біля лінії стіни й червоне, і синє - та сама стіна, лише погано виміряна
            val rough = k == Scan.Kind.UNEVEN || k == Scan.Kind.SLOPE
            val p = place(i)
            var bestOff = if (rough) 0.22 else 0.30
            lines.forEachIndexed { q, e ->
                val u = e.along
                val n = Vec(u.z, 0.0, -u.x)
                val s = (p - e.a).dot(u)
                val off = abs((p - e.a).dot(n))
                if (abs(d.dot(n)) >= (if (rough) 0.35 else 0.75) && s > -0.15 && s < flat(e.b - e.a).length + 0.15 && off < bestOff) {
                    bestOff = off
                    near0[i] = q
                }
            }
            if (near0[i] >= 0 && !rough) {
                val e = lines[near0[i]]
                val a = (p - e.a).dot(e.along) / size * 2 * Math.PI
                waves[near0[i] * 2 + face(e, d)].let {
                    it[0] += sin(a)
                    it[1] += cos(a)
                }
            }
        }
        for (i in 0 until t.n) {
            val k = t.kindOf(i)
            val p = place(i)
            val d = dir(i)
            val half = t.half[i].toDouble()
            if (abs(d.y) > 0.85) {
                // підлога закінчується на лінії: що за нею - зайве
                val behind = share >= 0.5 && abs(p.y - floorY) < 0.12 && lines.any { e ->
                    val s = (p - e.a).dot(e.along)
                    val off = (p - e.a).dot(e.inward)
                    s > 0 && s < flat(e.b - e.a).length && off < -size * 0.3 && off > if (k == Scan.Kind.UNKNOWN) -10.0 else -0.15
                }
                if (behind) continue
                val y = if (k == Scan.Kind.FLOOR) p.y + (floorY - p.y) * share else p.y
                out.add(p.x, y, p.z, d.x, d.y, d.z, k, half)
                continue
            }
            val rough = k == Scan.Kind.UNEVEN || k == Scan.Kind.SLOPE
            if (k == Scan.Kind.ROUND || rough && near0[i] < 0) {
                out.add(p.x, p.y, p.z, d.x, d.y, d.z, k, half)
                continue
            }
            if (near0[i] >= 0) {
                val best = lines[near0[i]]
                val u = best.along
                val n = Vec(u.z, 0.0, -u.x).let { if (it.dot(d) < 0) it * -1.0 else it }
                val w = near0[i] * 2 + face(best, d)
                val phase = atan2(waves[w][0], waves[w][1]) / (2 * Math.PI)
                val cell = Math.round((p - best.a).dot(u) / size - phase)
                // кілька рядів стали одним: зайві квадратики прибираємо
                if (share > 0.5 && !taken.add(((w.toLong() * 8192 + cell + 4096) * 8192) + floor(p.y / size + 1e-4).toLong() + 4096)) continue
                val to = best.a + u * ((cell + phase) * size)
                val q = Vec(to.x, p.y, to.z)
                val m = d + (n - d) * share
                val dir = m * (1 / m.length)
                val at = p + (q - p) * share
                out.add(at.x, at.y, at.z, dir.x, dir.y, dir.z, if (rough && share > 0.5) Scan.Kind.WALL else k, half)
                continue
            }
            // вертикальний кут лежить на обох своїх стінках: підсуваємо стінку, щоб пройшла через нього
            val level = flat(d).let { it * (1 / max(1e-9, it.length)) }
            var shift = 0.0
            var near = 0.6
            for (e in posts) {
                if (p.y < e.a.y - 0.2 || p.y > e.b.y + 0.2) continue
                val r = flat(e.a - p)
                val off = r.dot(level)
                val s = abs(r.x * level.z - r.z * level.x)
                if (abs(off) < 0.15 && s < near) {
                    near = s
                    shift = off
                }
            }
            out.add(p.x + level.x * shift * share, p.y, p.z + level.z * shift * share, d.x, d.y, d.z, k, half)
        }
        return out
    }

    /**
     * Рівняє підлогу: прибирає з неї низькі нерівності, закриває дірки й обрізає по лініях. share 0..1:
     * що більше, то вищі нерівності (до 15 см) і ширші дірки (до 50 см). Те, що торкається чогось
     * вищого - ніжка, тумба, диван, - лишається: робот має його об'їжджати.
     */
    fun floor(t: Scan.Tiles, edges: List<Edge>, share: Double, size: Double, floorY: Double, turn: Double): Scan.Tiles {
        if (share <= 0.0) return t
        fun x(k: Long) = (k shr 32).toInt()
        fun z(k: Long) = k.toInt()
        fun key(x: Int, z: Int) = (x.toLong() shl 32) or (z.toLong() and 0xFFFFFFFFL)
        fun cell(i: Int): Long {
            val p = t.place(i).turned(turn)
            return key(floor(p.x / size).toInt(), floor(p.z / size).toInt())
        }

        val limit = 0.03 + 0.12 * share
        val ground = HashSet<Long>()
        val top = HashMap<Long, Double>()
        for (i in 0 until t.n) {
            val k = t.kindOf(i)
            if (k == Scan.Kind.FLOOR) ground += cell(i)
            else if (k != Scan.Kind.UNKNOWN) top.merge(cell(i), t.at[i * 3 + 1] - floorY) { a, b -> max(a, b) }
        }
        if (ground.isEmpty()) return t
        // нерівність - низьке, біля якого нічого вищого і є підлога
        fun bump(c: Long): Boolean {
            val h = top[c] ?: return false
            if (h > limit) return false
            var floorNear = false
            for (dx in -2..2) for (dz in -2..2) {
                val q = key(x(c) + dx, z(c) + dz)
                if (abs(dx) < 2 && abs(dz) < 2 && (top[q] ?: 0.0) > limit) return false
                if (q in ground) floorNear = true
            }
            return floorNear
        }
        val bumps = top.keys.filterTo(HashSet()) { bump(it) }

        val lines = edges.filter { !it.upright && flat(it.b - it.a).length > 0.1 }
        fun behind(p: Vec) = lines.any { e ->
            val s = (p - e.a).dot(e.along)
            val off = (p - e.a).dot(e.inward)
            s > 0 && s < flat(e.b - e.a).length && off < -size * 0.3 && off > -0.5 * share
        }

        val all = HashSet(ground)
        all += bumps
        // дірка - клітинка, яку підлога оточує щонайменше з трьох боків не далі wide
        val wide = max(1, (0.5 * share / size).toInt())
        val x0 = all.minOf { x(it) }
        val x1 = all.maxOf { x(it) }
        val z0 = all.minOf { z(it) }
        val z1 = all.maxOf { z(it) }
        val fill = HashSet<Long>()
        if ((x1 - x0).toLong() * (z1 - z0) < 4_000_000) for (a in x0..x1) for (b in z0..z1) {
            val q = key(a, b)
            if (q in all || q in top) continue
            var sides = 0
            for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                for (o in 1..wide) {
                    val c = key(a + dx * o, b + dz * o)
                    if (c in top && c !in bumps) break        // за меблями - не рахується
                    if (c in all) {
                        sides++
                        break
                    }
                }
            }
            if (sides >= 3) fill += q
        }
        val out = Scan.Tiles()
        val level = HashSet(all)
        level += fill
        for (i in 0 until t.n) {
            val k = t.kindOf(i)
            val c = cell(i)
            if (k == Scan.Kind.FLOOR || c in bumps && k != Scan.Kind.UNKNOWN) continue
            val p = t.place(i)
            if (k == Scan.Kind.UNKNOWN && abs(p.y - floorY) < 0.12 && (c in level || behind(p))) continue
            out.add(p.x, p.y, p.z, t.dir[i * 3].toDouble(), t.dir[i * 3 + 1].toDouble(), t.dir[i * 3 + 2].toDouble(), k, t.half[i].toDouble())
        }
        for (c in level) {
            val p = Vec((x(c) + 0.5) * size, floorY, (z(c) + 0.5) * size).turned(-turn)
            if (!behind(p)) out.add(p.x, p.y, p.z, 0.0, 1.0, 0.0, Scan.Kind.FLOOR, size * 0.47)
        }
        return out
    }
}

/** Поправка карти на плані: поворот і зсув. */
class Fit(val turn: Double = 0.0, val x: Double = 0.0, val z: Double = 0.0) {
    fun of(p: Vec) = p.turned(turn) + Vec(x, 0.0, z)
    fun back(p: Vec) = (p - Vec(x, 0.0, z)).turned(-turn)

    /** Поправка d довкола місця c після цієї. */
    fun then(d: Double, tx: Double, tz: Double, c: Vec): Fit {
        val t = (Vec(x, 0.0, z) - c).turned(d) + c + Vec(tx, 0.0, tz)
        return Fit(turn + d, t.x, t.z)
    }

    /** Частина шляху до іншої поправки: щоб сітка підпливала, а не стрибала. */
    fun toward(o: Fit, k: Double) = Fit(turn + (o.turn - turn) * k, x + (o.x - x) * k, z + (o.z - z) * k)
}

/** Камера в координатах карти: де вона, осі знімка (праворуч, униз, уперед) і лінза в пікселях. */
class Lens3(val eye: Vec, val right: Vec, val down: Vec, val ahead: Vec, val fx: Double, val fy: Double, val cx: Double, val cy: Double, val w: Int, val h: Int) {
    companion object {
        fun of(pose: CameraPose, map: MapFrame, fx: Double, fy: Double, cx: Double, cy: Double, w: Int, h: Int) = Lens3(
            map.toMap(pose.point(Vec(0.0, 0.0, 0.0))), map.turn(pose.direction(Vec(1.0, 0.0, 0.0))),
            map.turn(pose.direction(Vec(0.0, 1.0, 0.0))), map.turn(pose.direction(Vec(0.0, 0.0, 1.0))), fx, fy, cx, cy, w, h
        )
    }

    fun far(p: Vec) = (p - eye).dot(ahead)
    fun u(p: Vec) = (p - eye).let { it.dot(right) / it.dot(ahead) * fx + cx }
    fun v(p: Vec) = (p - eye).let { it.dot(down) / it.dot(ahead) * fy + cy }
    fun ray(u: Double, v: Double) = right * ((u - cx) / fx) + down * ((v - cy) / fy) + ahead
}

/** Знімок глибини: щоб не шукати лінію там, де її затуляє диван. */
class DepthShot(val lens: Lens3, val depth: ShortArray, val sure: ByteArray) {
    fun hides(p: Vec): Boolean {
        val far = lens.far(p)
        if (far < 0.3) return false
        val u = lens.u(p).toInt()
        val v = lens.v(p).toInt()
        if (u !in 0 until lens.w || v !in 0 until lens.h) return false
        val i = v * lens.w + u
        if ((sure[i].toInt() and 0xFF) < Scan.SURE) return false
        return (depth[i].toInt() and 0xFFFF) / 1000.0 < far - 0.12 - 0.05 * far
    }
}

/**
 * Підганяє сітку під відео: шукає в кадрі справжні краї підлоги й вертикальні кути поруч із тими,
 * що на карті, і поволі підсуває карту до них. Лише для картинки: місце робота рахується окремо.
 */
class LineWatch {
    private companion object {
        const val SAMPLES = 24
        const val MOST = 0.15                      // далі 15 см не підсуваємо: то вже не та лінія
        const val MOST_TURN = 0.07
    }

    var fit = Fit()
        private set

    /** Лінії, які щойно впізнано у відео. */
    var caught: Set<Edge> = emptySet()
        private set
    private var emptyLooks = 0

    /** Погляди на вертикальний кут з різних місць: кожен каже, на якій прямій він стоїть. */
    private class Views(private val start: Vec) {
        private var xx = 1 / (0.1 * 0.1)
        private var xz = 0.0
        private var zz = 1 / (0.1 * 0.1)
        private var yx = start.x * xx
        private var yz = start.z * zz

        fun solve(n: Vec, d: Double, sigma: Double): Vec {
            val w = 1 / (sigma * sigma)
            xx += w * n.x * n.x
            xz += w * n.x * n.z
            zz += w * n.z * n.z
            yx += w * n.x * d
            yz += w * n.z * d
            val det = xx * zz - xz * xz
            return Vec((yx * zz - yz * xz) / det, start.y, (yz * xx - yx * xz) / det)
        }
    }

    private val views = HashMap<Edge, Views>()

    fun reset() {
        views.clear()
        fit = Fit()
        caught = emptySet()
        emptyLooks = 0
    }

    /** Знайдена в кадрі лінія: точки карти (вже з поправкою) і де їх видно насправді. */
    private class Found(val at: List<Vec>, val u: DoubleArray, val v: DoubleArray)

    private fun bright(grey: ByteArray, w: Int, h: Int, x: Double, y: Double): Int {
        val u = (x + 0.5).toInt().coerceIn(0, w - 1)
        val v = (y + 0.5).toInt().coerceIn(0, h - 1)
        return grey[v * w + u].toInt() and 0xFF
    }

    private fun find(grey: ByteArray, c: Lens3, a: Vec, b: Vec, reach: Double, hidden: DepthShot?): Found? {
        // частина лінії, яку видно в кадрі
        val seen = (0..60).map { a + (b - a) * (it / 60.0) }.filter { p ->
            c.far(p) in 0.35..6.0 && c.u(p) in 8.0..c.w - 9.0 && c.v(p) in 8.0..c.h - 9.0 && hidden?.hides(p) != true
        }
        if (seen.size < 8) return null
        val at = (0 until SAMPLES).map { seen[it * (seen.size - 1) / (SAMPLES - 1)] }
        val us = DoubleArray(SAMPLES) { c.u(at[it]) }
        val vs = DoubleArray(SAMPLES) { c.v(at[it]) }
        val long = Math.hypot(us.last() - us[0], vs.last() - vs[0])
        if (long < c.w * 0.07) return null
        val du = (us.last() - us[0]) / long
        val dv = (vs.last() - vs[0]) / long
        val pos = DoubleArray(SAMPLES) { (us[it] - us[0]) * du + (vs[it] - vs[0]) * dv }

        // у кожній точці дивимось упоперек лінії й беремо кілька найрізкіших перепадів яскравості
        val offs = Array(SAMPLES) { DoubleArray(4) }
        val sharp = Array(SAMPLES) { DoubleArray(4) }
        val count = IntArray(SAMPLES)
        var reachSum = 0.0
        for (k in 0 until SAMPLES) {
            val s = (c.fx * reach / c.far(at[k])).coerceIn(5.0, 46.0).toInt()
            reachSum += s
            val line = DoubleArray(2 * s + 7) { q ->
                val o = q - s - 3
                var sum = 0
                for (r in -2..2) sum += bright(grey, c.w, c.h, us[k] - dv * o + du * r * 2, vs[k] + du * o + dv * r * 2)
                sum / 5.0
            }
            val g = DoubleArray(2 * s + 3) { q -> (line[q + 3] + line[q + 4] - line[q] - line[q + 1]) / 2 }
            for (q in 1 until g.size - 1) {
                val m = abs(g[q])
                if (m < 7 || m < abs(g[q - 1]) || m <= abs(g[q + 1])) continue
                var slot = if (count[k] < 4) count[k]++ else {
                    val weak = (0..3).minByOrNull { abs(sharp[k][it]) }!!
                    if (abs(sharp[k][weak]) >= m) continue
                    weak
                }
                offs[k][slot] = q - 1.0 - s                 // середина між двома парами точок
                sharp[k][slot] = g[q]
            }
        }
        val width = reachSum / SAMPLES

        // пряма, на яку лягає найбільше перепадів одного знаку
        var bestScore = 0.0
        var best0 = 0.0
        var bestK = 0.0
        var bestSign = 0.0
        for (i in 0 until SAMPLES / 3) for (ci in 0 until count[i]) for (j in SAMPLES * 2 / 3 until SAMPLES) for (cj in 0 until count[j]) {
            if (sharp[i][ci] * sharp[j][cj] < 0) continue
            val k = (offs[j][cj] - offs[i][ci]) / max(1.0, pos[j] - pos[i])
            if (abs(k) > 0.2) continue
            val o = offs[i][ci] - k * pos[i]
            var score = 0.0
            var n = 0
            for (q in 0 until SAMPLES) for (cq in 0 until count[q]) {
                if (sharp[q][cq] * sharp[i][ci] > 0 && abs(offs[q][cq] - o - k * pos[q]) < 2.0) {
                    n++
                    score += 1 + 0.5 * min(abs(sharp[q][cq]), 60.0) / 60
                    break
                }
            }
            if (n < SAMPLES * 0.6) continue
            score -= 0.3 * SAMPLES * abs(o + k * pos[SAMPLES / 2]) / width      // ближча до очікуваної - краща
            if (score > bestScore) {
                bestScore = score
                best0 = o
                bestK = k
                bestSign = sharp[i][ci]
            }
        }
        if (bestScore <= 0) return null
        // уточнюємо за всіма, що лягли
        var n = 0.0
        var sp = 0.0
        var so = 0.0
        var pp = 0.0
        var po = 0.0
        for (q in 0 until SAMPLES) for (cq in 0 until count[q]) {
            if (sharp[q][cq] * bestSign > 0 && abs(offs[q][cq] - best0 - bestK * pos[q]) < 2.0) {
                n++
                sp += pos[q]
                so += offs[q][cq]
                pp += pos[q] * pos[q]
                po += pos[q] * offs[q][cq]
                break
            }
        }
        val det = n * pp - sp * sp
        if (det > 1) {
            bestK = (n * po - sp * so) / det
            best0 = (so - bestK * sp) / n
        }
        val take = listOf(SAMPLES / 8, SAMPLES / 2, SAMPLES * 7 / 8)
        return Found(
            take.map { at[it] },
            DoubleArray(3) { us[take[it]] - dv * (best0 + bestK * pos[take[it]]) },
            DoubleArray(3) { vs[take[it]] + du * (best0 + bestK * pos[take[it]]) }
        )
    }

    /** Одне вимірювання: зсув e (м) уздовж nx, nz для точки at, похибка sigma. */
    private class Pull(val line: Int, val at: Vec, val nx: Double, val nz: Double, val e: Double, val sigma: Double)

    private fun pulls(c: Lens3, upright: Boolean, f: Found, floorY: Double, line: Int): List<Pull> {
        val out = ArrayList<Pull>()
        val u = Vec(f.at[2].x - f.at[0].x, 0.0, f.at[2].z - f.at[0].z)
        for (k in 0..2) {
            val m = f.at[k]
            val r = c.ray(f.u[k], f.v[k])
            val far = c.far(m)
            if (upright) {
                val l = Math.hypot(r.x, r.z)
                if (l < 0.2) continue
                val nx = r.z / l
                val nz = -r.x / l
                out += Pull(line, m, nx, nz, -((m.x - c.eye.x) * nx + (m.z - c.eye.z) * nz), 0.008 + 1.5 * far / c.fx)
            } else {
                if (r.y > -0.03) continue
                val hit = c.eye + r * ((floorY - c.eye.y) / r.y)
                val l = Math.hypot(u.x, u.z)
                if (l < 1e-6 || (hit - c.eye).length > 7) continue
                val nx = u.z / l
                val nz = -u.x / l
                val tall = max(0.3, c.eye.y - floorY)
                out += Pull(line, m, nx, nz, (hit.x - m.x) * nx + (hit.z - m.z) * nz, 0.01 + 1.5 * far * far / (c.fx * tall))
            }
        }
        return out
    }

    /** Один кадр: шукає лінії й трохи підсуває поправку. true - щось упізнали. */
    fun look(grey: ByteArray, c: Lens3, edges: List<Edge>, floorY: Double, hidden: DepthShot?): Boolean {
        // загубили лінії - шукаємо ширше, тримаємо - не відволікаємось на сусідні
        val reach = if (emptyLooks > 4 || caught.isEmpty()) 0.13 else 0.07
        val all = ArrayList<Pull>()
        val got = LinkedHashSet<Edge>()
        val close = edges.sortedBy { min((it.a - c.eye).length, (it.b - c.eye).length) }.take(24)
        close.forEachIndexed { i, e ->
            val f = find(grey, c, fit.of(e.a), fit.of(e.b), reach, hidden) ?: return@forEachIndexed
            val p = pulls(c, e.upright, f, floorY, i)
            if (p.size >= 2) {
                all += p
                got += e
            }
        }
        caught = got
        if (all.isEmpty()) {
            emptyLooks++
            return false
        }
        emptyLooks = 0
        val off = HashMap<Int, Double>()
        var d = DoubleArray(3)
        for (round in 0..3) {
            // поворот, зсув x, зсув z; без доказів лишаються нулями
            val m = arrayOf(doubleArrayOf(1 / (0.03 * 0.03), 0.0, 0.0), doubleArrayOf(0.0, 1 / (0.08 * 0.08), 0.0), doubleArrayOf(0.0, 0.0, 1 / (0.08 * 0.08)))
            val y = DoubleArray(3)
            for (p in all) {
                val miss = off[p.line] ?: 0.0
                val trust = if (round == 0) 1.0 else 1 / (1 + (miss / 0.025) * (miss / 0.025))      // лінія, що тягне не туди, важить менше
                val w = trust / (p.sigma * p.sigma)
                val j = doubleArrayOf(p.nx * (p.at.z - c.eye.z) - p.nz * (p.at.x - c.eye.x), p.nx, p.nz)
                for (a in 0..2) {
                    y[a] += w * j[a] * p.e
                    for (b in 0..2) m[a][b] += w * j[a] * j[b]
                }
            }
            d = solve(m, y)
            for ((line, list) in all.groupBy { it.line }) {
                off[line] = list.maxOf { p -> abs(p.e - d[0] * (p.nx * (p.at.z - c.eye.z) - p.nz * (p.at.x - c.eye.x)) - d[1] * p.nx - d[2] * p.nz) }
            }
        }
        val next = fit.then(d[0] * 0.35, d[1] * 0.35, d[2] * 0.35, c.eye)
        val moved = next.of(c.eye) - c.eye
        if (moved.length < MOST && abs(next.turn) < MOST_TURN) fit = next
        return true
    }

    /** Щойно намальовану лінію дотягує до справжнього краю в кадрі. */
    fun refine(grey: ByteArray, c: Lens3, e: Edge, floorY: Double, hidden: DepthShot?): Boolean {
        val f = find(grey, c, fit.of(e.a), fit.of(e.b), 0.12, hidden) ?: return false
        val p = pulls(c, e.upright, f, floorY, 0)
        if (p.size < 2) return false
        if (e.upright) {
            // з одного місця видно лише напрямок на кут; глибину дають погляди з різних боків
            val v = views.getOrPut(e) { Views(e.a) }
            val eye = fit.back(c.eye)
            val n = Vec(p.sumOf { it.nx }, 0.0, p.sumOf { it.nz }).let { it * (1 / it.length) }
            // пряма, яку справді видно: через камеру, зі зсувом на виміряну похибку
            val seen = fit.of(e.a) + n * (p.sumOf { it.e } / p.size)
            val m = Vec(n.x, 0.0, n.z).turned(-fit.turn)
            val at = v.solve(m, m.dot(fit.back(seen) - eye) + m.dot(eye), p[0].sigma)
            e.b = Vec(at.x, e.b.y, at.z)
            e.a = Vec(at.x, e.a.y, at.z)
            return true
        }
        val first = p.first()
        val last = p.last()
        val dist = Math.hypot(last.at.x - first.at.x, last.at.z - first.at.z)
        if (dist < 0.1) return false
        // видно лише шматок довгої лінії: зсуваємо, але не повертаємо, бо дальній кінець поїхав би
        val k = if (dist < e.length * 0.3) 0.0 else ((last.e - first.e) / dist).coerceIn(-0.25, 0.25)
        val start = if (k == 0.0) p.sumOf { it.e } / p.size else first.e
        val ux = (last.at.x - first.at.x) / dist
        val uz = (last.at.z - first.at.z) / dist
        fun move(q: Vec): Vec {
            val w = fit.of(q)
            val s = (w.x - first.at.x) * ux + (w.z - first.at.z) * uz
            val by = ((start + k * s) * 0.6).coerceIn(-0.12, 0.12)
            return fit.back(w + Vec(first.nx * by, 0.0, first.nz * by))
        }
        e.a = move(e.a)
        e.b = move(e.b)
        return true
    }

    private fun solve(m: Array<DoubleArray>, y: DoubleArray): DoubleArray {
        val a = Array(3) { m[it].copyOf() + y[it] }
        for (i in 0..2) {
            val p = (i..2).maxByOrNull { abs(a[it][i]) }!!
            val t = a[i]
            a[i] = a[p]
            a[p] = t
            if (abs(a[i][i]) < 1e-12) return DoubleArray(3)
            for (r in 0..2) if (r != i) {
                val k = a[r][i] / a[i][i]
                for (q in i..3) a[r][q] -= k * a[i][q]
            }
        }
        return DoubleArray(3) { a[it][3] / a[it][it] }
    }
}
