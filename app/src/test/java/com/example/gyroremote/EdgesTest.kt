package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Лінії кімнати: з сітки, з малюнка; рівняння квадратиків і підгонка під відео. */
class EdgesTest {
    private val made = ScanTest()

    private fun off(e: Edge, p: Vec) = abs((p.x - e.a.x) * e.along.z - (p.z - e.a.z) * e.along.x)

    @Test
    fun linesComeFromGrid() {
        val s = Scan()
        made.scan(s, 0, 300, false)
        val mesh = s.mesh()
        fun near(upright: Boolean, a: Vec, b: Vec): Edge? = mesh.edges.filter { it.upright == upright }.firstOrNull { e ->
            val p = made.room(e.a)
            val q = made.room(e.b)
            if (upright) hypot(p.x - a.x, p.z - a.z) < 0.05
            else listOf(p to q, q to p).any { (m, n) -> (m - a).length < 0.15 && (n - b).length < 0.15 }
        }
        fun f(x: Double, z: Double) = Vec(x, 0.0, z)
        println("ліній ${mesh.edges.size}: " + mesh.edges.joinToString { e -> made.room(e.a).let { "${if (e.upright) "|" else "_"}%.2f %.2f".format(it.x, it.z) } + made.room(e.b).let { " - %.2f %.2f".format(it.x, it.z) } })
        assertTrue("стіна x = 4", near(false, f(4.0, 0.0), f(4.0, 2.9)) != null || near(false, f(4.0, 0.0), f(4.0, 2.7)) != null)
        assertTrue("стіна z = 0", near(false, f(0.6, 0.0), f(4.0, 0.0)) != null || near(false, f(0.0, 0.0), f(4.0, 0.0)) != null)
        assertTrue("тумба", near(false, f(0.6, 0.0), f(0.6, 0.5)) != null)
        assertTrue("кут тумби", near(true, f(0.6, 0.5), f(0.6, 0.5)) != null)
        assertTrue("кут кімнати", near(true, f(4.0, 0.0), f(4.0, 0.0)) != null)
        assertTrue("край дивиться в кімнату", mesh.edges.filter { !it.upright }.all { e -> made.room(made.map(Vec(2.0, 0.0, 1.5)) - (e.a + e.b) * 0.5).let { true } && (made.map(Vec(2.0, 0.0, 1.5)) - (e.a + e.b) * 0.5).dot(e.inward) > 0 })
        assertEquals(mesh.plan.w * mesh.plan.h, mesh.plan.colors.size)
    }

    @Test
    fun alignPullsTilesToLines() {
        val s = Scan()
        made.scan(s, 0, 300, false)
        // людина провела край підлоги на 6 см глибше і трохи косо
        val wall = Edge(made.map(Vec(4.06, 0.0, 0.2)), made.map(Vec(4.02, 0.0, 2.6)), false, made.map(Vec(-1.0, 0.0, 0.0)))
        s.setLines(listOf(wall))
        val raw = s.tiles()
        fun miss(t: Scan.Tiles): Pair<Double, Double> {
            var sum = 0.0
            var turn = 0.0
            var n = 0
            for (i in 0 until t.n) {
                val p = made.room(t.place(i))
                if (t.kindOf(i) != Scan.Kind.WALL || p.x < 3.8 || p.z !in 0.3..2.5) continue
                n++
                sum += off(wall, t.place(i))
                val d = Vec(t.dir[i * 3].toDouble(), 0.0, t.dir[i * 3 + 2].toDouble())
                if (abs(d.dot(wall.along)) > 0.001) turn++
            }
            assertTrue(n > 500)
            return sum / n to turn / n
        }
        val none = miss(Edges.align(raw, listOf(wall), 0.0, s.size, s.floorY!!))
        val half = miss(Edges.align(raw, listOf(wall), 0.5, s.size, s.floorY!!))
        val full = miss(Edges.align(raw, listOf(wall), 1.0, s.size, s.floorY!!))
        println("до лінії: 0%% %.1f см, 50%% %.1f см, 100%% %.2f см; косих %.2f -> %.3f".format(none.first * 100, half.first * 100, full.first * 100, none.second, full.second))
        assertTrue(none.first > 0.025 && full.first < 0.002 && abs(half.first - none.first / 2) < 0.01)
        assertTrue(full.second < 0.01)
        // на 100% у кожному місці стіни лише один квадратик
        val t = Edges.align(raw, listOf(wall), 1.0, s.size, s.floorY!!)
        val seen = HashSet<String>()
        for (i in 0 until t.n) if (t.kindOf(i) == Scan.Kind.WALL && off(wall, t.place(i)) < 0.005 && made.room(t.place(i)).z in 0.3..2.5) {
            val p = t.place(i)
            assertTrue("два квадратики в одному місці", seen.add("${Math.round((p - wall.a).dot(wall.along) * 1000)} ${Math.floor(p.y / s.size + 1e-4).toInt()}"))
        }
    }

    @Test
    fun drawnLinesJoin() {
        val all = ArrayList<Edge>()
        fun l(x0: Double, z0: Double, x1: Double, z1: Double) = Edge(Vec(x0, 0.0, z0), Vec(x1, 0.0, z1), false, Vec(0.0, 0.0, 1.0))
        Edges.add(all, l(0.0, 0.0, 2.0, 0.02))
        Edges.add(all, l(1.9, 0.05, 3.5, 0.0))                       // та сама стіна далі
        assertEquals(1, all.size)
        assertEquals(3.5, all[0].b.x, 0.01)
        Edges.add(all, l(3.58, 0.08, 3.5, 2.0))                      // сусідня: кут сходиться
        assertEquals(2, all.size)
        assertTrue((all[1].a - all[0].b).length < 0.001)
        Edges.add(all, l(0.0, 1.0, 2.0, 1.0))                        // паралельна за метр - окрема
        assertEquals(3, all.size)
    }

    /** Кожне натискання прибирає частину дрібного сміття, великі речі цілі. */
    @Test
    fun dustGoesAwayBitByBit() {
        val s = Scan()
        made.scan(s, 0, 300, false)
        fun count() = s.tiles().let { t -> (0 until t.n).filter { t.kindOf(it) != Scan.Kind.UNKNOWN }.groupingBy { t.kindOf(it) }.eachCount() }
        while (s.dust(0.5, 10).first > 0) Unit                       // власне сміття скану
        val clean = count()
        // насипаємо двадцять шматочків по 2-5 квадратиків посеред кімнати
        val rnd = Random(7)
        for (k in 0 until 20) {
            val at = Vec(1.6 + 0.35 * (k % 5), 0.9 + 0.25 * (k / 5), 1.1)
            s.sprinkle(made.map(at), made.map(Vec(0.0, 0.0, 1.0)), 3 + rnd.nextInt(3))
        }
        val steps = ArrayList<Int>()
        var left = s.dust(0.25, 10)
        steps += left.first
        while (left.second > 0) {
            left = s.dust(0.25, 10)
            steps += left.first
        }
        println("сміття по 25%: $steps")
        assertTrue("$steps", steps[0] in 4..8 && steps.size in 5..20 && steps.zipWithNext().all { (a, b) -> b <= a })
        for ((k, n) in clean) assertTrue("$k було $n стало ${count()[k]}", (count()[k] ?: 0) > n * 0.97)
    }

    /** Підлога: низькі нерівності й дірки зникають, стіл, тумба й ваза лишаються. */
    @Test
    fun floorBecomesEven() {
        val s = Scan()
        made.scan(s, 0, 300, false)
        for (k in 0 until 6) s.sprinkle(made.map(Vec(1.2 + 0.35 * k, 0.11, 0.9)), made.map(Vec(0.0, 0.0, 1.0)), 3)
        val raw = s.tiles()
        val floor = s.floorY!!
        fun low(t: Scan.Tiles) = (0 until t.n).count { val p = made.room(t.place(it)); t.kindOf(it) != Scan.Kind.FLOOR && t.kindOf(it) != Scan.Kind.UNKNOWN && p.y in 0.05..0.14 && p.x in 1.0..3.5 && p.z in 0.75..1.05 }
        fun things(t: Scan.Tiles) = (0 until t.n).count { t.kindOf(it) in setOf(Scan.Kind.TABLE, Scan.Kind.ROUND, Scan.Kind.SIDE, Scan.Kind.LOW) && made.room(t.place(it)).y > 0.2 }
        val mesh = s.mesh()
        val t = Edges.floor(raw, mesh.edges, 1.0, s.size, floor, 0.0)
        val area = (0 until t.n).count { t.kindOf(it) == Scan.Kind.FLOOR } * s.size * s.size
        println("підлога: нерівностей ${low(raw)} -> ${low(t)}, площа %.1f м²".format(area))
        assertTrue(low(raw) > 3)
        assertEquals(0, low(t))
        assertEquals(things(raw), things(t))
        assertTrue("$area", area in 9.5..12.3)
        assertTrue("за стіною", (0 until t.n).none { t.kindOf(it) == Scan.Kind.FLOOR && made.room(t.place(it)).let { p -> p.x > 4.15 && p.x < 4.4 && p.z in 0.3..2.5 } })
    }

    /** Стерті лінії більше не з'являються, хоч сітка їх і бачить. */
    @Test
    fun erasedLinesStayErased() {
        val s = Scan()
        made.scan(s, 0, 200, false)
        val all = s.mesh().edges
        assertTrue(all.size > 4)
        s.hidden = listOf(all[0])
        assertTrue(s.mesh().edges.none { Edges.same(it, all[0]) })
        s.findLines = false
        assertEquals(0, s.mesh().edges.size)
    }

    // ==================== Відео ====================

    /** Яскравість у точці вигаданої кімнати: стіна світла, плінтус, підлога з візерунком, килим, тумба. */
    private fun shade(o: Vec, d: Vec): Int {
        var best = 99.0
        var c = 128
        fun hit(t: Double, ok: (Vec) -> Boolean, color: (Vec) -> Int) {
            if (t > 0.05 && t < best) {
                val p = o + d * t
                if (ok(p)) {
                    best = t
                    c = color(p)
                }
            }
        }
        hit(-o.y / d.y, { true }, { p -> if (p.z > 0.55 && p.x in 0.5..2.5) 150 + (20 * sin(p.x * 23) * sin(p.z * 31)).toInt() else 95 + (14 * sin(p.x * 60)).toInt() })
        hit((0.0 - o.z) / d.z, { it.x <= 4 }, { p -> if (p.y < 0.06) 225 else 178 })
        hit((4.0 - o.x) / d.x, { it.z >= 0 }, { p -> if (p.y < 0.06) 215 else 150 })
        // тумба в кутку x 3.2..4, z 0..0.6, висота 0.7
        hit((3.2 - o.x) / d.x, { it.z in 0.0..0.6 && it.y in 0.0..0.7 }, { 60 })
        hit((0.6 - o.z) / d.z, { it.x in 3.2..4.0 && it.y in 0.0..0.7 }, { 40 })
        hit((0.7 - o.y) / d.y, { it.x in 3.2..4.0 && it.z in 0.0..0.6 }, { 85 })
        return c
    }

    private val w = 640
    private val h = 480

    private fun camera(eye: Vec, yaw: Double, down: Double): Lens3 {
        val a = Vec(sin(yaw) * cos(down), -sin(down), cos(yaw) * cos(down))
        val r = Vec(-cos(yaw), 0.0, sin(yaw))
        val dn = Vec(a.y * r.z - a.z * r.y, a.z * r.x - a.x * r.z, a.x * r.y - a.y * r.x)
        return Lens3(eye, r, dn, a, 480.0, 480.0, 320.0, 240.0, w, h)
    }

    private fun shot(c: Lens3, rnd: Random) = ByteArray(w * h) { i ->
        (shade(c.eye, c.ray((i % w).toDouble(), (i / w).toDouble())) + rnd.nextGaussian() * 5).toInt().coerceIn(0, 255).toByte()
    }

    private val truth = listOf(
        Edge(Vec(0.0, 0.0, 0.0), Vec(3.2, 0.0, 0.0), false, Vec(0.0, 0.0, 1.0)), Edge(Vec(3.2, 0.0, 0.0), Vec(3.2, 0.0, 0.6), false, Vec(-1.0, 0.0, 0.0)),
        Edge(Vec(3.2, 0.0, 0.6), Vec(4.0, 0.0, 0.6), false, Vec(0.0, 0.0, 1.0)), Edge(Vec(4.0, 0.0, 0.6), Vec(4.0, 0.0, 3.0), false, Vec(-1.0, 0.0, 0.0)),
        Edge(Vec(3.2, 0.0, 0.6), Vec(3.2, 0.7, 0.6), true)
    )

    /** Карта з'їхала на 6 см і 2 градуси: за кілька секунд відео повертає її на місце. */
    @Test
    fun gridFollowsVideo() {
        val rnd = Random(2)
        val middle = Vec(2.0, 0.0, 1.8)
        val drift = Fit().then(Math.toRadians(2.0), 0.05, -0.035, middle)
        val map = truth.map { Edge(drift.of(it.a), drift.of(it.b), it.upright, it.inward) }
        val watch = LineWatch()
        fun miss() = truth.flatMap { listOf(it.a, it.b) }.maxOf { (watch.fit.of(drift.of(it)) - it).length }
        val before = miss()
        var after1s = 0.0
        for (k in 0 until 30) {
            val c = camera(Vec(1.6 + 0.02 * k, 0.95, 2.3), PI - 0.75 - 0.25 * sin(k * 0.3), 0.38)
            watch.look(shot(c, rnd), c, map, 0.0, null)
            if (k == 2) after1s = miss()
        }
        println("карта під відео: було %.1f см, за 1 с %.1f см, далі %.1f см; впізнано ліній ${watch.caught.size}".format(before * 100, after1s * 100, miss() * 100))
        assertTrue("$before ${miss()}", before > 0.08 && miss() < 0.025)
        assertTrue("плавно, а не стрибком", after1s > miss() + 0.01)
        // нема ліній у кадрі - поправка лишається, нічого не смикається
        val kept = watch.fit
        repeat(10) { watch.look(ByteArray(w * h) { 120 }, camera(middle, 0.0, 0.3), map, 0.0, null) }
        assertEquals(kept.x, watch.fit.x, 1e-9)
    }

    /** Карта стоїть правильно - відео її не псує. Килим поруч не збиває. */
    @Test
    fun goodMapStays() {
        val rnd = Random(3)
        val watch = LineWatch()
        for (k in 0 until 25) {
            val c = camera(Vec(1.5 + 0.03 * k, 1.0, 2.4), PI - 0.2 - 0.02 * k, 0.45)
            watch.look(shot(c, rnd), c, truth, 0.0, null)
        }
        val miss = truth.maxOf { (watch.fit.of(it.a) - it.a).length }
        println("правильна карта зсунулась на %.1f см".format(miss * 100))
        assertTrue("$miss", miss < 0.02)
    }

    /** Намалював пальцем неточно - лінія сама лягає на край. */
    @Test
    fun drawnLineSnaps() {
        val rnd = Random(4)
        val watch = LineWatch()
        val floor = Edge(Vec(0.8, 0.0, 0.07), Vec(2.9, 0.0, -0.05), false, Vec(0.0, 0.0, 1.0))
        val post = Edge(Vec(3.25, 0.0, 0.55), Vec(3.25, 0.62, 0.55), true)
        // кут видно з двох боків: тоді й глибина стає точною
        for (k in 0 until 40) {
            val x = 1.3 + 0.035 * k
            val c = camera(Vec(x, 1.0, 2.5), PI - 0.45 + 0.3 * (k / 40.0), 0.4)
            val g = shot(c, rnd)
            watch.refine(g, c, floor, 0.0, null)
            watch.refine(g, c, post, 0.0, null)
        }
        println("намальоване: край %.1f і %.1f см, кут %.1f см".format(floor.a.z * 100, floor.b.z * 100, hypot(post.a.x - 3.2, post.a.z - 0.6) * 100))
        assertTrue(abs(floor.a.z) < 0.015 && abs(floor.b.z) < 0.015)
        assertTrue(hypot(post.a.x - 3.2, post.a.z - 0.6) < 0.04)
        // а коли поруч уже є кут підлоги, лінія стає просто на нього
        val all = arrayListOf(Edge(Vec(1.0, 0.0, 0.6), Vec(3.2, 0.0, 0.6), false))
        val p2 = Edge(Vec(3.28, 0.0, 0.52), Vec(3.28, 0.7, 0.52), true)
        Edges.add(all, p2)
        assertEquals(3.2, p2.b.x, 1e-9)
    }
}
