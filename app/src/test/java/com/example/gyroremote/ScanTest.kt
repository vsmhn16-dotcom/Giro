package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Обходимо вигадану кімнату з камерою глибини й перевіряємо кольори сітки. */
class ScanTest {
    private val w = 160
    private val h = 90
    val f = 118.0
    private val waves = 0.012
    private val tilt = 0.5                                    // кімната повернута відносно карти
    private val frame = MapFrame(0.0, Vec(0.0, 0.0, 0.0))

    // кімната 4 на 3 м: стіл, кругла ваза, тумба в кутку, штора на стіні z = 3
    private val vase = Vec(3.0, 0.0, 2.0)
    private val radius = 0.22

    fun room(p: Vec) = p.turned(-tilt)
    fun map(p: Vec) = p.turned(tilt)
    private fun curtain(x: Double) = 2.86 + 0.05 * sin(2 * PI * x / 0.24)

    /** Відстань уздовж променя до найближчого предмета; промінь у координатах кімнати. */
    private fun ray(o: Vec, d: Vec, withCup: Boolean): Double {
        var best = 99.0
        fun hit(t: Double, ok: (Vec) -> Boolean) {
            if (t > 0.05 && t < best && ok(o + d * t)) best = t
        }
        if (d.y < 0) hit(-o.y / d.y) { true }
        hit((0.0 - o.x) / d.x) { true }
        hit((4.0 - o.x) / d.x) { true }
        hit((0.0 - o.z) / d.z) { true }
        hit((3.0 - o.z) / d.z) { true }
        if (d.y < 0) hit((0.7 - o.y) / d.y) { it.x in 0.8..1.8 && it.z in 1.7..2.4 }               // стіл
        // тумба 60 на 50, висота 50 см
        if (d.y < 0) hit((0.5 - o.y) / d.y) { it.x < 0.6 && it.z < 0.5 }
        hit((0.6 - o.x) / d.x) { it.z < 0.5 && it.y < 0.5 }
        hit((0.5 - o.z) / d.z) { it.x < 0.6 && it.y < 0.5 }
        fun tube(c: Vec, r: Double, low: Double, high: Double) {
            val a = d.x * d.x + d.z * d.z
            val b = (o.x - c.x) * d.x + (o.z - c.z) * d.z
            val k = (o.x - c.x) * (o.x - c.x) + (o.z - c.z) * (o.z - c.z) - r * r
            val q = b * b - a * k
            if (q > 0) hit((-b - sqrt(q)) / a) { it.y in low..high }
        }
        tube(vase, radius, 0.0, 0.8)
        if (withCup) tube(Vec(2.0, 0.0, 0.6), 0.25, 0.0, 1.7)                                       // людина, яка потім піде
        if (d.z > 0) {
            var t = (2.80 - o.z) / d.z
            val end = (2.92 - o.z) / d.z
            while (t < end && t < best) {
                val p = o + d * t
                if (p.x !in 1.6..3.6 || p.y > 1.9) break
                if (p.z > curtain(p.x)) {
                    best = t
                    break
                }
                t += 0.008
            }
        }
        return best
    }

    /** place - де в координатах ARCore стоїть кімната: після перезапуску щоразу інакше. */
    fun scan(s: Scan, from: Int, to: Int, person: Boolean, turn: Double = 0.0, shift: Vec = Vec(0.0, 0.0, 0.0)) =
        shots(from, to, person, turn, shift) { depth, sure, pose -> s.addDepth(w, h, depth, sure, f, f, 80.0, 45.0, pose, frame) }

    /** Те саме, але кожен знімок глибини віддаємо take. */
    fun shots(
        from: Int, to: Int, person: Boolean, turn: Double = 0.0, shift: Vec = Vec(0.0, 0.0, 0.0), spin: Double = 0.37,
        take: (ShortArray, ByteArray, CameraPose) -> Unit
    ) {
        fun map(p: Vec) = p.turned(tilt + turn)
        fun room(p: Vec) = p.turned(-tilt - turn)
        val rnd = Random(6L + from)
        for (k in from until to) {
            val t = k * 0.049
            val eye = Vec(2.0 + 0.9 * cos(t), 1.2, 1.4 + 0.6 * sin(t))
            val yaw = k * spin
            val down = 0.25 + 0.3 * sin(k * 0.9)
            // осі камери ARCore у кімнаті: X праворуч, Y угору, Z назад
            val fwd = Vec(sin(yaw) * cos(down), -sin(down), cos(yaw) * cos(down))
            val right = Vec(-cos(yaw), 0.0, sin(yaw))
            val up = Vec(right.y * fwd.z - right.z * fwd.y, right.z * fwd.x - right.x * fwd.z, right.x * fwd.y - right.y * fwd.x)
            val m = listOf(right, up, fwd * -1.0).map { map(it) }
            val e = map(eye) + shift
            val pose = CameraPose(
                floatArrayOf(
                    m[0].x.toFloat(), m[0].y.toFloat(), m[0].z.toFloat(), 0f, m[1].x.toFloat(), m[1].y.toFloat(), m[1].z.toFloat(), 0f,
                    m[2].x.toFloat(), m[2].y.toFloat(), m[2].z.toFloat(), 0f, e.x.toFloat(), e.y.toFloat(), e.z.toFloat(), 1f
                )
            )
            val depth = ShortArray(w * h)
            val sure = ByteArray(w * h) { -1 }
            val drift = 1 + rnd.nextGaussian() * 0.008               // увесь знімок трохи ближче чи далі
            val a = rnd.nextDouble() * 6                            // і хвилі, як у справжньої камери
            val b = rnd.nextDouble() * 6
            for (v in 0 until h) for (u in 0 until w) {
                val d = room(pose.direction(Vec((u - 80) / f, (v - 45) / f, 1.0)))
                val z = ray(eye, d, person) * drift * (1 + rnd.nextGaussian() * 0.004 + waves * sin(u * 0.11 + a) * sin(v * 0.13 + b))
                val i = v * w + u
                depth[i] = if (z > 8) 0 else (z * 1000).toInt().toShort()
                if (rnd.nextInt(60) == 0) depth[i] = (300 + rnd.nextInt(2500)).toShort()            // хибні точки
                if (rnd.nextInt(10) == 0) sure[i] = 20
            }
            take(depth, sure, pose)
        }
    }

    fun flat(x0: Double, x1: Double, z0: Double, z1: Double, y: Double) =
        Scan.Face(false, Vec(0.0, 1.0, 0.0), listOf(Vec(x0, y, z0), Vec(x1, y, z0), Vec(x1, y, z1), Vec(x0, y, z1)).map { map(it) })

    /** Що насправді в цьому місці кімнати; null - край чи стик, там не судимо. */
    private fun truth(p: Vec): Set<Scan.Kind>? {
        val toVase = hypot(p.x - vase.x, p.z - vase.z)
        return when {
            abs(toVase - radius) < 0.06 && p.y in 0.15..0.7 -> setOf(Scan.Kind.ROUND)
            toVase < 0.4 -> null
            p.y < 0.05 && p.x in 0.8..3.8 && p.z in 0.2..2.6 -> setOf(Scan.Kind.FLOOR)
            abs(p.y - 0.7) < 0.05 && p.x in 0.9..1.7 && p.z in 1.8..2.3 -> setOf(Scan.Kind.TABLE)
            abs(p.y - 0.5) < 0.05 && p.x in 0.1..0.5 && p.z in 0.1..0.4 -> setOf(Scan.Kind.LOW)
            abs(p.x - 0.6) < 0.05 && p.y in 0.1..0.4 && p.z in 0.1..0.4 || abs(p.z - 0.5) < 0.05 && p.y in 0.1..0.4 && p.x in 0.1..0.5 -> setOf(Scan.Kind.SIDE)
            p.x > 3.93 && p.y in 0.15..1.5 && p.z in 0.2..2.6 || p.z < 0.07 && p.y in 0.15..1.5 && p.x in 0.8..3.8 -> setOf(Scan.Kind.WALL)
            p.z in 2.78..2.95 && p.y in 0.2..1.5 && p.x in 1.8..3.4 -> setOf(Scan.Kind.UNEVEN)
            else -> null
        }
    }

    private fun check(t: Scan.Tiles, title: String, waves: Boolean = true) {
        val all = HashMap<Scan.Kind, IntArray>()
        val wrong = HashMap<String, Int>()
        for (i in 0 until t.n) {
            val right = truth(room(t.place(i))) ?: continue
            val k = t.kindOf(i)
            if (k == Scan.Kind.UNKNOWN) continue
            val c = all.getOrPut(right.first()) { IntArray(2) }
            c[1]++
            if (k in right) c[0]++ else wrong.merge("${right.first()}>$k", 1, Int::plus)
        }
        println("$title: " + all.entries.sortedBy { it.key }.joinToString { "${it.key} ${it.value[0]}/${it.value[1]}" } + "  помилки: $wrong")
        for (k in listOf(Scan.Kind.FLOOR, Scan.Kind.TABLE, Scan.Kind.LOW, Scan.Kind.SIDE, Scan.Kind.WALL, Scan.Kind.ROUND) + if (waves) listOf(Scan.Kind.UNEVEN) else emptyList()) {
            val c = all[k] ?: IntArray(2)
            val need = when (k) {
                Scan.Kind.UNEVEN -> 0.3                          // штору плутаємо зі стіною радше, ніж стіну зі шторою
                Scan.Kind.SIDE -> 0.6
                Scan.Kind.ROUND -> 0.75
                else -> 0.95
            }
            assertTrue("$k ${c[0]} з ${c[1]}", c[1] > 20 && c[0] >= c[1] * need)
        }
    }

    @Test
    fun coloursAreRight() {
        val s = Scan()
        // ARCore домалював підлогу далеко за стіну і ще одну площину в повітрі посеред кімнати
        s.addFaces(listOf(flat(0.2, 6.5, 0.2, 2.8, 0.0), flat(1.9, 2.6, 0.9, 1.6, 0.55)))
        scan(s, 0, 40, true)
        s.tiles()
        scan(s, 40, 300, false)
        val began = System.nanoTime()
        val t = s.tiles()
        val mesh = s.mesh(t)
        println("квадратиків ${t.n}, мс ${(System.nanoTime() - began) / 1_000_000}")
        assertEquals(t.n * 120, mesh.data.capacity())
        check(t, "скан")

        var ghosts = 0
        var person = 0
        var beyond = 0
        for (i in 0 until t.n) {
            val p = room(t.place(i))
            if (p.x in 1.9..2.6 && p.z in 0.9..1.6 && p.y in 0.4..0.7) ghosts++
            if (hypot(p.x - 2.0, p.z - 0.6) < 0.35 && p.y in 0.2..1.6) person++
            if (p.x > 4.3) {
                beyond++
                assertEquals(Scan.Kind.UNKNOWN, t.kindOf(i))     // за стіною не бачили: сіре
            }
        }
        println("привидів $ghosts, від людини $person, сірих за стіною $beyond")
        assertTrue("площина в повітрі зникла: $ghosts", ghosts < 15)
        assertTrue("людина зникла: $person", person < 25)
        assertTrue(beyond > 500)

        // файл зберігає те саме
        val out = ByteArrayOutputStream()
        s.write(out)
        val r = Scan()
        assertTrue(r.read(ByteArrayInputStream(out.toByteArray())))
        val again = r.tiles()
        check(again, "з файлу, ${out.size() / 1024} КБ")
        assertTrue("${t.n} ${again.n}", abs(t.n - again.n) < t.n * 0.03)
        // дрібніший квадратик: дірок не стає
        r.resize(0.03)
        check(r.tiles(), "поділене на 3 см", false)
        r.resize(0.10)
        assertTrue(r.tiles().n in 500 until again.n)
    }

    @Test
    fun fineTiles() {
        val s = Scan(0.03)
        scan(s, 0, 260, false)
        check(s.tiles(), "відразу по 3 см", false)
    }

    @Test
    fun rowsFollowWalls() {
        val s = Scan()
        scan(s, 0, 200, false)
        val t = s.tiles()
        // квадратики стін дивляться рівно вздовж осей кімнати
        var off = 0
        var n = 0
        for (i in 0 until t.n) if (t.kindOf(i) == Scan.Kind.WALL) {
            n++
            val d = room(Vec(t.dir[i * 3].toDouble(), t.dir[i * 3 + 1].toDouble(), t.dir[i * 3 + 2].toDouble()))
            if (maxOf(abs(d.x), abs(d.z)) < 0.9995) off++
        }
        println("рівних стін ${n - off}/$n")
        assertTrue(n > 1000 && off < n * 0.1)
    }

    /** Сітка з версій 3.0-3.1 відкривається, кубики 10 см діляться на дрібні без дірок. */
    @Test
    fun opensOldFile() {
        val out = ByteArrayOutputStream()
        java.io.DataOutputStream(java.util.zip.GZIPOutputStream(out)).use { o ->
            fun vec(x: Double, y: Double, z: Double) = listOf(x, y, z).forEach { o.writeFloat(it.toFloat()) }
            o.writeInt(0x474E3031)
            o.writeInt(0)
            o.writeInt(400)
            for (i in 0 until 400) {
                vec(0.05 + 0.1 * (i % 20), 0.01, 0.05 + 0.1 * (i / 20))
                vec(0.0, 1.0, 0.0)
            }
            o.writeInt(1)
            o.writeByte(2)
            vec(0.5, 0.9, 0.5)
            vec(1.0, 0.0, 0.0)
        }
        val s = Scan()
        assertTrue(s.read(ByteArrayInputStream(out.toByteArray())))
        val t = s.tiles()
        val kinds = (0 until t.n).groupingBy { t.kindOf(it) }.eachCount()
        assertEquals(1600, kinds[Scan.Kind.FLOOR])
        assertEquals(1, kinds[Scan.Kind.ROUND])
    }

    @Test
    fun facesMerge() {
        val s = Scan()
        s.addFaces(listOf(flat(0.0, 1.0, 0.0, 1.0, 0.0)))
        s.addFaces(listOf(flat(0.0, 3.0, 0.0, 2.0, 0.02)))
        assertEquals(1, s.faces.size)
        s.addFaces(listOf(flat(0.2, 0.9, 0.0, 0.8, 0.0)))            // менша не заступає більшу
        assertEquals(6.0, s.faces[0].area, 0.01)
        s.addFaces(listOf(flat(0.0, 1.0, 0.0, 1.0, 0.72)))           // стіл над підлогою - окремо
        assertEquals(2, s.faces.size)
        // без карти глибини віримо площинам: підлога і стіл, нічого сірого
        val t = s.tiles()
        val kinds = (0 until t.n).groupingBy { t.kindOf(it) }.eachCount()
        assertEquals(setOf(Scan.Kind.FLOOR, Scan.Kind.TABLE), kinds.keys)
        assertEquals(6.0 / 0.0025, kinds.getValue(Scan.Kind.FLOOR).toDouble(), 250.0)
    }

    /** Людині потрібні лише підлога і стіна: решта зникає, але повертається. */
    @Test
    fun onlyChosenKinds() {
        val s = Scan()
        scan(s, 0, 200, false)
        val all = s.mesh()
        s.only = setOf(Scan.Kind.FLOOR, Scan.Kind.WALL)
        s.oneWall = true
        val few = s.mesh()
        for (k in Scan.Kind.values()) if (k != Scan.Kind.FLOOR && k != Scan.Kind.WALL) assertEquals(k.title, 0.0, few.areas[k.ordinal], 1e-9)
        assertEquals(all.areas[Scan.Kind.FLOOR.ordinal], few.areas[Scan.Kind.FLOOR.ordinal], 1e-6)
        val sides = all.areas[Scan.Kind.WALL.ordinal] + all.areas[Scan.Kind.SIDE.ordinal] + all.areas[Scan.Kind.ROUND.ordinal]
        assertEquals(sides, few.areas[Scan.Kind.WALL.ordinal], 1e-6)
        // місце звіряємо за всім, що бачили
        assertEquals(all.raw.n, few.raw.n)
        s.only = null
        s.oneWall = false
        assertEquals(all.vertices, s.mesh().vertices)
    }
}
