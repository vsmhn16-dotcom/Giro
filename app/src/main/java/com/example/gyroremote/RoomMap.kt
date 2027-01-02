package com.example.gyroremote

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

// Тут лише розрахунки, без Android: так їх можна перевіряти окремими тестами.
// Координати як в ARCore: метри, Y угору, X і Z - підлога.
// Кут напрямку: atan2(x, z); більший кут = лівіше, якщо дивитись зверху.

data class Vec(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Double) = Vec(x * k, y * k, z * k)
    fun dot(o: Vec) = x * o.x + y * o.y + z * o.z
    val length get() = sqrt(dot(this))
    val azimuth get() = atan2(x, z)

    /** Відстань по підлозі, без різниці висот. */
    fun floorDistance(o: Vec) = hypot(x - o.x, z - o.z)

    /** Поворот навколо вертикалі. */
    fun turned(a: Double) = Vec(x * cos(a) + z * sin(a), y, -x * sin(a) + z * cos(a))
}

/** Кут у межах -PI..PI. */
fun wrapAngle(a: Double): Double {
    var r = a % (2 * PI)
    if (r > PI) r -= 2 * PI
    if (r < -PI) r += 2 * PI
    return r
}

class MapMarker(val id: Int, var name: String, val pos: Vec, val dir: Double, val floor: Boolean)
/** photo - ім'я файлу зі знімком того, що видно з точки; порожньо - фото нема. */
class MapPoint(var name: String, val pos: Vec, val heading: Double, var photo: String = "")

/**
 * Одне вимірювання мітки в координатах ARCore.
 * dir - куди дивиться мітка на стіні або куди показує її верх, якщо вона на підлозі.
 * sure - чи можна вірити dir.
 */
class MarkerSight(
    val id: Int, val pos: Vec, val dir: Double, val floor: Boolean, val distance: Double, val ms: Long,
    val sure: Boolean = true, val normal: Vec = Vec(0.0, 1.0, 0.0)
)

/**
 * Де телефон на карті кімнати.
 *
 * ARCore рахує рух від місця, де його увімкнули, і потроху помиляється. Мітки на стінах
 * стоять на місці, тому за ними карта щоразу стає на своє місце, а похибка зникає.
 */
class RoomTracker {
    companion object {
        const val MAX_DISTANCE = 4.5          // далі мітка вимірюється надто грубо
        const val YAW_DISTANCE = 2.5          // ближче - можна вірити й повороту мітки
        const val SAVE_DISTANCE = 3.0
        const val SAVE_SIGHTS = 12            // стільки вимірювань до запису нової мітки
        const val SAVE_SPREAD = 0.05
        const val KNOWN_SIGHTS = 5
        const val MEMORY_MS = 60_000L         // стільки пам'ятаємо, де бачили мітку
        const val FRESH_MS = 1_500L
        const val BASELINE = 1.0              // дві мітки на такій відстані дають точний поворот
        const val JUMP = 0.6                  // різка поправка: віримо лише після повторів
        const val JUMP_TIMES = 10
        const val PATH_STEP = 0.1
    }

    val markers = sortedMapOf<Int, MapMarker>()
    val points = mutableListOf<MapPoint>()

    /** Кути периметра на підлозі, у порядку, в якому їх намальовано. Лінія замкнена. */
    val loop = mutableListOf<Vec>()

    /** Лінії кімнати, намальовані вручну: край підлоги й вертикальні кути. */
    val edges = mutableListOf<Edge>()

    /** Висота підлоги на карті; null - ще не бачили. */
    var floorY: Double? = null

    /** Куди на карті північ; null - не задано. */
    var north: Double? = null

    /** Чи знаємо, як координати ARCore лягають на карту. */
    var located = true
        private set
    private var yaw = 0.0
    private var shift = Vec(0.0, 0.0, 0.0)

    private var camera = Vec(0.0, 0.0, 0.0)          // у координатах ARCore
    private var cameraDir = 0.0
    private val sights = HashMap<Int, ArrayDeque<MarkerSight>>()
    private var jumps = 0

    val path = mutableListOf<Vec>()
    var walked = 0.0
        private set
    private var lastStep: Vec? = null

    /** На скільки метрів мітка востаннє поправила місце. */
    var correction = 0.0
        private set

    /** Де була кожна точка в координатах ARCore: лише щоб порівняти похибку без міток. */
    private val rawPoints = HashMap<MapPoint, Vec>()

    val position get() = toMap(camera)
    val heading get() = wrapAngle(cameraDir + yaw)

    /** Копія зв'язку світу ARCore з картою для інших потоків. */
    val frame get() = MapFrame(yaw, shift)

    fun toMap(world: Vec) = world.turned(yaw) + shift
    fun toWorld(map: Vec) = (map - shift).turned(-yaw)

    /** Нова сесія ARCore: її початок координат з картою ще не пов'язаний. */
    fun startSession() {
        yaw = 0.0
        shift = Vec(0.0, 0.0, 0.0)
        located = markers.isEmpty()
        if (located) {                          // без міток старі точки прив'язати нема до чого
            points.clear()
            loop.clear()
            edges.clear()
            north = null
            floorY = null
        }
        forgetSights()
        path.clear()
        walked = 0.0
        lastStep = null
        correction = 0.0
        rawPoints.clear()
    }

    /** ARCore зупинявся: збережені вимірювання могли зсунутись. */
    fun forgetSights() {
        sights.clear()
        jumps = 0
    }

    fun clear() {
        markers.clear()
        points.clear()
        loop.clear()
        edges.clear()
        startSession()
    }

    /** ARCore побачив підлогу на такій висоті (у своїх координатах). */
    fun onFloor(worldY: Double) {
        if (!located) return
        val y = worldY + shift.y
        val old = floorY
        floorY = if (old == null || abs(old - y) > 0.15) y else old + (y - old) * 0.2
    }

    /** Де промінь із камери торкається підлоги, на карті. Далі 8 м не віримо. */
    fun floorHit(origin: Vec, direction: Vec): Vec? {
        val floor = floorY ?: return null
        val o = toMap(origin)
        val d = direction.turned(yaw)
        if (d.y > -0.02) return null
        val k = (floor - o.y) / d.y
        if (k <= 0) return null
        val hit = o + d * k
        return if (hit.floorDistance(o) > 8) null else hit
    }

    fun onCamera(world: Vec, direction: Double) {
        camera = world
        cameraDir = direction
        val last = lastStep
        if (last == null) {
            lastStep = world
        } else if (world.floorDistance(last) >= PATH_STEP) {
            walked += world.floorDistance(last)
            lastStep = world
            if (located) {
                path += toMap(world)
                if (path.size > 3000) path.removeAt(0)
            }
        }
    }

    fun addPoint(name: String): MapPoint {
        val p = MapPoint(name, position, heading)
        points += p
        rawPoints[p] = camera
        return p
    }

    /** Відстань від телефона до точки, метри: з поправкою міток і без неї (лише ARCore). */
    fun errorTo(p: MapPoint): Pair<Double, Double?> =
        position.floorDistance(p.pos) to rawPoints[p]?.floorDistance(camera)

    /** Повертає мітку, якщо її щойно вперше записано на карту. */
    fun onSight(s: MarkerSight): MapMarker? {
        if (s.distance > MAX_DISTANCE) return null
        val list = sights.getOrPut(s.id) { ArrayDeque() }
        // мітка "перескочила" - старі вимірювання вже не про це місце
        if (list.isNotEmpty() && list.last().pos.floorDistance(s.pos) > 1.0) list.clear()
        list.addLast(s)
        while (list.size > 20) list.removeFirst()

        if (markers[s.id] == null) {
            if (!located || s.distance > SAVE_DISTANCE || list.size < SAVE_SIGHTS) return null
            val e = estimate(list) ?: return null
            if (e.spread > SAVE_SPREAD || e.dir == null) return null
            val m = MapMarker(s.id, "Мітка ${s.id}", toMap(e.pos), wrapAngle(e.dir + yaw), e.floor)
            markers[s.id] = m
            return m
        }
        if (list.size >= KNOWN_SIGHTS) align(s.ms)
        return null
    }

    /** dir = null - поворот мітки ще не виміряно надійно. */
    private class Estimate(val pos: Vec, val dir: Double?, val floor: Boolean, val spread: Double, val distance: Double)

    private fun estimate(list: Collection<MarkerSight>): Estimate? {
        if (list.isEmpty()) return null
        fun mid(v: List<Double>) = v.sorted()[v.size / 2]
        val pos = Vec(mid(list.map { it.pos.x }), mid(list.map { it.pos.y }), mid(list.map { it.pos.z }))
        val good = list.filter { it.sure && it.distance <= YAW_DISTANCE }
        val dir = if (good.size < KNOWN_SIGHTS) null else {
            val base = good.last().dir
            base + mid(good.map { wrapAngle(it.dir - base) })
        }
        val floor = list.count { it.floor } * 2 > list.size
        return Estimate(pos, dir, floor, mid(list.map { (it.pos - pos).length }), mid(list.map { it.distance }))
    }

    private fun align(now: Long) {
        // усі знайомі мітки, які бачили нещодавно
        val seen = sights.mapNotNull { (id, list) ->
            val m = markers[id] ?: return@mapNotNull null
            if (list.size < KNOWN_SIGHTS || now - list.last().ms > MEMORY_MS) return@mapNotNull null
            val e = estimate(list) ?: return@mapNotNull null
            Triple(m, e, now - list.last().ms < FRESH_MS)
        }
        val fresh = seen.filter { it.third }
        if (fresh.isEmpty()) return

        val newYaw = yawFromPair(seen) ?: run {
            // різниця між поворотом мітки на карті і тим, що бачимо
            val turns = fresh.mapNotNull { (m, e, _) ->
                if (e.dir == null || m.floor != e.floor) null else wrapAngle(m.dir - e.dir - yaw)
            }
            if (turns.isEmpty()) {
                if (!located) return               // мітку видно здалеку: поворот ще ненадійний
                yaw
            } else {
                // одна мітка вимірює поворот грубо, тому вже відомий поворот міняємо потроху
                yaw + if (located) turns.average() * 0.1 else turns.first()
            }
        }
        // місце - за мітками, які видно зараз, ближчі важать більше
        var sum = Vec(0.0, 0.0, 0.0)
        var weights = 0.0
        for ((m, e) in fresh) {
            val w = 1 / (0.3 + e.distance * e.distance)
            sum += (m.pos - e.pos.turned(newYaw)) * w
            weights += w
        }
        val newShift = sum * (1 / weights)

        val before = position
        val target = camera.turned(newYaw) + newShift
        val jump = before.floorDistance(target)
        val k = when {
            !located -> 1.0
            jump > JUMP -> if (++jumps >= JUMP_TIMES) 1.0 else return
            else -> 0.25
        }
        jumps = 0
        if (located) correction = jump
        located = true
        yaw = wrapAngle(yaw + wrapAngle(newYaw - yaw) * k)
        shift = before + (target - before) * k - camera.turned(yaw)
    }

    /** Поворот карти за двома чи більше мітками: напрямок між ними набагато точніший. */
    private fun yawFromPair(seen: List<Triple<MapMarker, Estimate, Boolean>>): Double? {
        if (seen.size < 2) return null
        val cm = seen.fold(Vec(0.0, 0.0, 0.0)) { a, t -> a + t.first.pos } * (1.0 / seen.size)
        val cw = seen.fold(Vec(0.0, 0.0, 0.0)) { a, t -> a + t.second.pos } * (1.0 / seen.size)
        var s = 0.0
        var c = 0.0
        var size = 0.0
        for ((m, e) in seen) {
            val a = m.pos - cm
            val b = e.pos - cw
            c += a.x * b.x + a.z * b.z
            s += a.x * b.z - a.z * b.x
            size = maxOf(size, hypot(b.x, b.z))
        }
        if (size * 2 < BASELINE || abs(c) + abs(s) < 1e-6) return null
        return atan2(s, c)
    }

    class Guide(val distance: Double, val turn: Double)

    /** Куди йти до точки: метри і кут (плюс - ліворуч, мінус - праворуч). */
    fun guideTo(target: Vec): Guide {
        val d = target - position
        return Guide(hypot(d.x, d.z), wrapAngle(d.azimuth - heading))
    }
}
