package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Карта має стати на своє місце після перезапуску: за міткою і за самою кімнатою. */
class PlaceTest {
    private val made = ScanTest()

    /**
     * Мітка на стіні в at дивиться в бік azimuth. Кожен знімок дає справжній і дзеркальний напрямок,
     * і здалеку часто здається, що правильний - дзеркальний. size - похибка надрукованого розміру.
     */
    private fun sight(at: Vec, azimuth: Double, eye: Vec, ms: Long, rnd: Random, size: Double): MarkerSight {
        val r = at - eye
        val far = r.length * size * (1 + rnd.nextGaussian() * 0.01)
        val d = r * (1 / r.length)
        val look = (eye - at).azimuth
        val real = azimuth + rnd.nextGaussian() * 0.05
        val twin = 2 * look - azimuth + rnd.nextGaussian() * 0.05
        val good = rnd.nextDouble() < 0.6
        val better = 1 + rnd.nextDouble()
        return MarkerSight(1, eye + d * far, if (good) real else twin, false, far, ms, better > 1.4, Vec(0.0, 0.0, 1.0), eye, if (good) twin else real, better)
    }

    /** 300 запусків: карта ніколи не стає повернутою. Поки стоїмо на місці - чесно чекає. */
    @Test
    fun markerNeverFlips() {
        val rnd = Random(8)
        var worst = 0.0
        var waited = 0
        var off = 0.0
        repeat(300) {
            val t = RoomTracker()
            t.markers[1] = MapMarker(1, "Мітка 1", Vec(0.0, 1.0, 0.0), 0.0, false)
            t.startSession()
            // карта відносно ARCore повернута як завгодно
            val turn = rnd.nextDouble() * 2 * PI - PI
            val shift = Vec(rnd.nextDouble() * 4, 0.0, rnd.nextDouble() * 4)
            fun world(p: Vec) = (p - shift).turned(-turn)
            val x = 0.4 + rnd.nextDouble() * 1.0
            val still = it % 3 == 0
            for (k in 0 until 40) {
                val eye = Vec(if (still) x else x - 0.9 * k / 40, 1.2, 1.9)
                val e = world(eye)
                t.onCamera(e, 0.0)
                t.onSight(sight(world(Vec(0.0, 1.0, 0.0)), wrapAngle(-turn), e, k * 150L, rnd, 1.06))
            }
            if (!t.located) waited++ else {
                // повертаємо тестову точку карти у світ: наскільки карта крива
                val p = t.toMap(world(Vec(3.0, 0.0, 3.0)))
                val q = t.toMap(world(Vec(0.0, 0.0, 0.0)))
                worst = maxOf(worst, abs(wrapAngle((p - q).azimuth - Vec(3.0, 0.0, 3.0).azimuth)))
                off = maxOf(off, q.floorDistance(Vec(0.0, 0.0, 0.0)))
            }
        }
        println("мітка: найгірший поворот %.0f градусів, зсув %.0f см, не певен %d з 300".format(Math.toDegrees(worst), off * 100, waited))
        assertTrue("поворот ${Math.toDegrees(worst)}", worst < Math.toRadians(15.0))
        assertTrue("дарма чекає: $waited", waited < 130)
    }

    private fun map(): Scan.Mesh {
        val s = Scan()
        made.scan(s, 0, 300, false)
        floorY = 0.0
        tiles = s.tiles()
        floorY = s.floorY!!
        return s.mesh()
    }

    private lateinit var tiles: Scan.Tiles
    private var floorY = 0.0

    /** Після перезапуску телефон дивиться довкола кілька секунд і знаходить себе без жодної мітки. */
    @Test
    fun roomFindsPlace() {
        map()
        val match = RoomMatch(tiles, floorY)
        assertTrue(match.usable)
        val rnd = Random(3)
        var worst = 0.0
        var turnOff = 0.0
        var lost = 0
        var time = 0L
        repeat(12) { n ->
            val turn = rnd.nextDouble() * 2 * PI - PI
            val shift = Vec(rnd.nextDouble() * 3, 0.0, rnd.nextDouble() * 3)
            val live = Scan(0.10)
            val from = 400 + n * 31
            made.scan(live, from, from + 22, false, turn, shift)
            val t = live.tiles()
            val eye = Vec(0.0, 0.0, 0.0).let { made.room(it) }.let { _ ->
                val k = (from + 21) * 0.049
                Vec(2.0 + 0.9 * cos(k), 1.2, 1.4 + 0.6 * sin(k)).turned(0.5 + turn) + shift
            }
            val view = RoomMatch.View.of(t, live.floorY ?: 0.0, eye)
            val began = System.nanoTime()
            val p = match.find(view, emptyList())
            time = maxOf(time, System.nanoTime() - began)
            if (p == null) lost++ else {
                val right = eye - shift
                worst = maxOf(worst, p.of(eye).floorDistance(right.turned(-turn)))
                turnOff = maxOf(turnOff, abs(wrapAngle(p.turn + turn)))
                // мітка поруч лише пришвидшує
                val m = Vec(1.0, 1.0, 0.0)
                val q = match.find(view, listOf(made.map(m) to m.turned(0.5 + turn) + shift))
                assertNotNull(q)
                assertTrue(q!!.of(eye).floorDistance(right.turned(-turn)) < 0.12)
            }
            // хибне місце, повернуте на 60 градусів, видно відразу
            val wrong = match.check(view, RoomMatch.Place(-turn + 1.05, 0.0, 0.0, 0.0).let { w -> (eye - shift).turned(-turn).let { at -> eye.turned(w.turn).let { e -> RoomMatch.Place(w.turn, at.x - e.x, at.z - e.z, 0.0) } } })
            assertTrue("хибне ${wrong.score}", wrong.score < RoomMatch.POOR)
        }
        println("за кімнатою: місце ±%.0f см, поворот ±%.1f градуса, не певен %d з 12, %d мс".format(worst * 100, Math.toDegrees(turnOff), lost, time / 1_000_000))
        assertTrue("$worst $turnOff", worst < 0.1 && turnOff < Math.toRadians(2.5))
        assertTrue("$lost", lost <= 3)
    }

    /** Мітку записано з дзеркальним кутом: кімната виправляє і місце, і саму мітку. */
    @Test
    fun roomFixesWrongMarker() {
        val t = RoomTracker()
        t.markers[1] = MapMarker(1, "Мітка 1", Vec(0.0, 1.0, 0.0), 1.1, false)        // насправді 0
        t.startSession()
        val rnd = Random(1)
        for (k in 0 until 30) {
            val eye = Vec(0.9 - 0.03 * k, 1.2, 1.5)
            t.onCamera(eye, 0.0)
            t.onSight(sight(Vec(0.0, 1.0, 0.0), 0.0, eye, k * 150L, rnd, 1.0))
        }
        assertTrue(t.located && !t.proven)
        assertTrue("крива", abs(t.heading) > 0.9)
        t.byRoom(0.0, 0.0, 0.0, 4500)
        assertTrue(t.proven)
        assertEquals(0.0, t.heading, 1e-6)
        assertEquals(0.0, t.markers[1]!!.dir, 0.1)
        // далі мітка вже не крутить карту
        for (k in 0 until 40) {
            val eye = Vec(0.0 + 0.02 * k, 1.2, 1.5)
            t.onCamera(eye, 0.0)
            t.onSight(sight(Vec(0.0, 1.0, 0.0), 0.0, eye, 5000 + k * 150L, rnd, 1.0))
        }
        assertTrue(abs(t.heading) < 0.03 && t.position.floorDistance(Vec(0.78, 0.0, 1.5)) < 0.06)
    }

    /** Мітку перевісили на 30 см вище: карта лишається на підлозі. */
    @Test
    fun floorHoldsHeight() {
        val t = RoomTracker()
        t.markers[1] = MapMarker(1, "Мітка 1", Vec(0.0, 1.0, 0.0), 0.0, false)
        t.floorY = 0.0
        t.startSession()
        t.onFloor(-1.2)
        val rnd = Random(2)
        for (k in 0 until 40) {
            val eye = Vec(0.9 - 0.03 * k, 0.0, 1.5)
            t.onCamera(eye, 0.0)
            t.onSight(sight(Vec(0.0, 0.1, 0.0), 0.0, eye, k * 150L, rnd, 1.0))         // над підлогою 1,3 м замість 1
        }
        assertTrue(t.located)
        assertEquals(0.0, t.toMap(Vec(0.0, -1.2, 0.0)).y, 0.01)
    }

    /**
     * Увесь шлях: телефон увімкнули деінде, він роздивляється, знаходить себе, далі ARCore потроху
     * пливе, а потім карту різко повертає на 60 градусів. Щоразу має повернутись на місце.
     */
    @Test
    fun staysInPlace() {
        map()
        var late = 0
        var worst = 0.0
        var wrong = 0
        repeat(8) { n ->
            val rnd = Random(20L + n)
            val sense = RoomSense()
            sense.setMap(tiles, floorY)
            assertTrue(sense.ready)
            val turn = rnd.nextDouble() * 2 * PI - PI
            val shift = Vec(rnd.nextDouble() * 3, 0.0, rnd.nextDouble() * 3)
            val t = RoomTracker()
            t.startSession(true)
            assertTrue(!t.located)
            var ms = 0L
            var found = -1
            var k = 0
            var broken = -1
            // телефон у руках повертається повільно, градусів 7 за знімок
            made.shots(300 + n * 41, 300 + n * 41 + 160, false, turn, shift, 0.12) { depth, sure, pose ->
                ms += 200
                k++
                val eye = pose.point(Vec(0.0, 0.0, 0.0))
                val facing = pose.direction(Vec(0.0, 0.0, 1.0)).azimuth
                t.onCamera(eye, facing)
                if (k == 90) {                                // мітка збрехала: карту повернуло
                    t.byRoom(t.frame.yaw + 1.05, t.frame.shift.x + 0.8, t.frame.shift.z, ms)
                    broken = k
                }
                val s = sense.look(160, 90, depth, sure, made.f, made.f, 80.0, 45.0, pose, facing, floorY, if (t.located) t.frame else null, emptyList(), ms)
                s?.place?.let { t.byRoom(it.turn, it.x, it.z, ms) }
                if (t.located) {
                    val off = t.position.floorDistance((eye - shift).turned(-turn))
                    val bad = off > 0.25 || abs(wrapAngle(t.frame.yaw + turn)) > 0.1
                    if (found < 0) {
                        found = k
                        if (bad) wrong++
                    }
                    if (broken > 0 && !bad) broken = -k
                    if (k in 60..89 || k > 140) worst = maxOf(worst, off)
                }
            }
            println("  запуск $n: знайшов за $found знімків, після збою - за ${-broken - 90}")
            if (found < 0 || found > 60 || broken > 0) late++
        }
        println("тримає місце: ±%.0f см, хибно $wrong, пізно $late з 8".format(worst * 100))
        assertEquals(0, wrong)
        assertTrue("$late", late <= 1)
    }

    /** Карта прив'язується за міткою відразу, а далі не частіше ніж раз на 10 секунд і не пливе. */
    @Test
    fun bindsEveryTenSeconds() {
        val t = RoomTracker()
        t.markers[1] = MapMarker(1, "Мітка 1", Vec(0.0, 1.0, 0.0), 0.0, false)
        t.startSession()
        val rnd = Random(4)
        var binds = 0
        var last = 0L
        var first = -1L
        var worst = 0.0
        for (k in 0 until 400) {
            val ms = 1000 + k * 150L                          // хвилина перед міткою
            val real = Vec(0.9 * cos(k * 0.05), 1.2, 1.6)
            val drift = Vec(k * 0.0005, 0.0, 0.0)             // ARCore пливе: 20 см за хвилину
            t.onCamera(real + drift, 0.0)
            t.onSight(sight(Vec(0.0, 1.0, 0.0) + drift, 0.0, real + drift, ms, rnd, 1.03))
            if (!t.located) continue
            if (first < 0) first = ms
            if (t.boundMs != last) {
                if (ms - first > 4000) {
                    binds++
                    if (last - first > 4000) assertTrue("${t.boundMs - last}", t.boundMs - last >= 10_000)
                }
                last = t.boundMs
            }
            if (ms - first > 4000) worst = maxOf(worst, t.position.floorDistance(real))
        }
        println("прив'язка: перша за %.1f с, далі $binds разів за хвилину, місце ±%.0f см".format((first - 1000) / 1000.0, worst * 100))
        assertTrue("$first", first in 0..4000)
        assertTrue("$binds", binds in 4..6)
        assertTrue("$worst", worst < 0.15)
        assertEquals("Мітка 1", t.boundBy)
    }
}
