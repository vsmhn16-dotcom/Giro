package com.example.gyroremote

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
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

class MapMarker(val id: Int, var name: String, var pos: Vec, var dir: Double, val floor: Boolean)
/** photo - ім'я файлу зі знімком того, що видно з точки; порожньо - фото нема. */
class MapPoint(var name: String, var pos: Vec, val heading: Double, var photo: String = "")

/**
 * Одне вимірювання мітки в координатах ARCore.
 * dir - куди дивиться мітка на стіні або куди показує її верх, якщо вона на підлозі.
 * sure - чи можна вірити dir.
 *
 * Здалеку квадрат, повернутий трохи ліворуч, виглядає так само, як повернутий праворуч. Тому є ще
 * twin - дзеркальний напрямок, і better - у скільки разів перший точніше лягає на знімок.
 */
class MarkerSight(
    val id: Int, val pos: Vec, val dir: Double, val floor: Boolean, val distance: Double, val ms: Long,
    val sure: Boolean = true, val normal: Vec = Vec(0.0, 1.0, 0.0),
    val eye: Vec? = null, val twin: Double? = null, val better: Double = 1.0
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
        const val KEEP_SIGHTS = 40
        const val MEMORY_MS = 60_000L         // стільки пам'ятаємо, де бачили мітку
        const val FRESH_MS = 1_500L
        const val BASELINE = 1.0              // дві мітки на такій відстані дають точний поворот
        const val JUMP = 0.6                  // різка поправка: віримо лише після повторів
        const val JUMP_TIMES = 10
        const val BIND_MS = 10_000L           // карту прив'язуємо до кімнати не частіше
        const val SETTLE_MS = 4_000L          // перша прив'язка уточнюється стільки часу
        const val PATH_STEP = 0.1
    }

    val markers = sortedMapOf<Int, MapMarker>()
    val points = mutableListOf<MapPoint>()

    /** Кути периметра на підлозі, у порядку, в якому їх намальовано. Лінія замкнена. */
    val loop = mutableListOf<Vec>()

    /** Лінії кімнати, намальовані вручну: край підлоги й вертикальні кути. */
    val edges = mutableListOf<Edge>()

    /** Лінії, які сітка знаходить сама: чи показувати і які з них стерто. */
    var findLines = true
    val hidden = mutableListOf<Edge>()

    /** Фото кутів кімнати: за ними карта стає точно на місце. */
    val corners = mutableListOf<CornerPhoto>()

    /** Висота підлоги на карті; null - ще не бачили. */
    var floorY: Double? = null

    /** Куди на карті північ; null - не задано. */
    var north: Double? = null

    /** Чи знаємо, як координати ARCore лягають на карту. */
    var located = true
        private set
    private var yaw = 0.0
    private var shift = Vec(0.0, 0.0, 0.0)

    /** У скільки разів карта більша за світ ARCore: щоразу він міряє кімнату трохи інакше. */
    var scale = 1.0
        private set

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

    /** Видиме не сходиться з картою: місцю поки не віримо. */
    fun doubt() {
        proven = false
    }

    /** Знайомі мітки, які видно просто зараз: де вони на карті й де в координатах ARCore. */
    fun anchors(now: Long): List<Pair<Vec, Vec>> = sights.mapNotNull { (id, list) ->
        val m = markers[id] ?: return@mapNotNull null
        if (list.size < 3 || now - list.last().ms > 5000) return@mapNotNull null
        estimate(list)?.let { m.pos to it.pos }
    }

    /** Висота камери над підлогою; NaN - підлоги ще не бачили. */
    val high get() = worldFloor?.let { (camera.y - it) * scale } ?: Double.NaN

    /** На скільки метрів і радіанів нове місце відрізняється від теперішнього. */
    fun gap(p: RoomMatch.Place): Pair<Double, Double> = position.floorDistance(p.of(camera * scale)) to abs(wrapAngle(p.turn - yaw))

    /** Де була кожна точка в координатах ARCore: лише щоб порівняти похибку без міток. */
    private val rawPoints = HashMap<MapPoint, Vec>()

    val position get() = toMap(camera)
    val heading get() = wrapAngle(cameraDir + yaw)

    /** Копія зв'язку світу ARCore з картою для інших потоків. */
    val frame get() = MapFrame(yaw, shift, scale)

    fun toMap(world: Vec) = (world * scale).turned(yaw) + shift
    fun toWorld(map: Vec) = (map - shift).turned(-yaw) * (1 / scale)

    /** ARCore цього разу міряє інакше: міняємо масштаб, а телефон на карті лишається, де був. */
    fun rescale(k: Double) {
        val at = position
        scale = k
        place(at)
    }

    /** Повертає карту так, як вона лежала: після скасованого розтягування. */
    fun putBack(f: MapFrame) {
        yaw = f.yaw
        scale = f.scale
        shift = f.shift
        path.clear()
        forgetSights()
    }

    /** Розтягує карту: усе, що на ній є, стає на нові місця, а сама вона - точно за кутами. */
    fun stretch(s: Stretch) {
        for (m in markers.values) m.pos = s.of(m.pos)
        for (p in points) p.pos = s.of(p.pos)
        for (i in loop.indices) loop[i] = s.of(loop[i])
        for (e in edges + hidden) {
            e.a = s.of(e.a)
            e.b = s.of(e.b)
        }
        for (i in corners.indices) corners[i] = s.of(corners[i])
        path.clear()
        scale = 1.0
        yaw = s.turn
        place(s.place(camera) + Vec(0.0, position.y, 0.0))
        // мітки, які щойно добре бачили, ставимо за самим виміром
        for ((id, list) in sights) {
            val m = markers[id] ?: continue
            if (list.size < 10) continue
            val e = estimate(list) ?: continue
            if (e.distance < YAW_DISTANCE && m.pos.floorDistance(toMap(e.pos)) < 0.5) m.pos = toMap(e.pos)
        }
        proven = true
        located = true
    }

    /**
     * Нова сесія ARCore: її початок координат з картою ще не пов'язаний.
     * byRoom - є сітка кімнати, за якою місце знайдеться й без міток.
     */
    fun startSession(byRoom: Boolean = false) {
        yaw = 0.0
        scale = 1.0
        shift = Vec(0.0, 0.0, 0.0)
        located = markers.isEmpty() && !byRoom
        if (located) {                          // без міток старі точки прив'язати нема до чого
            points.clear()
            loop.clear()
            edges.clear()
            hidden.clear()
            corners.clear()
            north = null
            floorY = null
        }
        worldFloor = null
        proven = false
        forgetSights()
        path.clear()
        walked = 0.0
        lastStep = null
        correction = 0.0
        rawPoints.clear()
        born.clear()
    }

    /** ARCore зупинявся: збережені вимірювання могли зсунутись. */
    fun forgetSights() {
        sights.clear()
        jumps = 0
        photoMs = -60_000L
        boundMs = 0L                            // перша ж мітка прив'яже карту, не чекаючи
    }

    fun clear() {
        markers.clear()
        points.clear()
        loop.clear()
        edges.clear()
        hidden.clear()
        corners.clear()
        findLines = true
        startSession()
    }

    /**
     * ARCore побачив підлогу на такій висоті (у своїх координатах). Висоту карти ставимо саме за
     * підлогою: мітка міряє її грубо, а перевішену вище мітку взагалі не слід слухати.
     */
    fun onFloor(worldY: Double) {
        val map = floorY
        if (map == null) {
            if (located) floorY = worldY * scale + shift.y
            worldFloor = worldY
            return
        }
        val before = worldFloor
        worldFloor = if (before == null || abs(before - worldY) > 0.15) worldY else before + (worldY - before) * 0.2
        shift = Vec(shift.x, map - worldFloor!! * scale, shift.z)
    }

    /** Висота підлоги в координатах ARCore, поки відкритий екран. */
    private var worldFloor: Double? = null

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

    private val born = HashMap<Int, Long>()          // коли мітку записано вперше

    /** Місце записаної мітки уточнено: карту варто зберегти. */
    var refined = false

    /** Повертає мітку, якщо її щойно вперше записано на карту. */
    fun onSight(s: MarkerSight): MapMarker? {
        if (s.distance > MAX_DISTANCE) return null
        val list = sights.getOrPut(s.id) { ArrayDeque() }
        // мітка "перескочила" - старі вимірювання вже не про це місце
        if (list.isNotEmpty() && list.last().pos.floorDistance(s.pos) > 1.0) list.clear()
        // потрібні погляди з різних місць: поки стоїмо, нове вимірювання заступає попереднє
        val last = list.lastOrNull()
        val before = if (list.size > 1) list[list.size - 2] else null
        if (last != null && before != null && list.size > KNOWN_SIGHTS && last.eye != null && s.eye != null && before.eye != null &&
            (s.eye - before.eye).length < 0.04
        ) list.removeLast()
        list.addLast(s)
        while (list.size > KEEP_SIGHTS) list.removeFirst()

        if (markers[s.id] == null) {
            if (!located || s.distance > SAVE_DISTANCE || list.size < SAVE_SIGHTS) return null
            val e = estimate(list) ?: return null
            if (e.spread > SAVE_SPREAD || e.dir == null) return null
            val m = MapMarker(s.id, "Мітка ${s.id}", toMap(e.pos), wrapAngle(e.dir + yaw), e.floor)
            markers[s.id] = m
            born[s.id] = s.ms
            return m
        }
        // щойно записану мітку ще пів хвилини уточнюємо з кожним поглядом
        val since = born[s.id]
        if (since != null) {
            if (s.ms - since < 30_000 && list.first().ms <= since) {
                val m = markers.getValue(s.id)
                val e = estimate(list)
                if (e?.dir != null && e.spread <= SAVE_SPREAD) {
                    m.pos = toMap(e.pos)
                    m.dir = wrapAngle(e.dir + yaw)
                    refined = true
                }
                return null
            }
            born.remove(s.id)
        }
        if (list.size >= KNOWN_SIGHTS) align(s.ms)
        return null
    }

    /** dir = null - поворот мітки ще не виміряно надійно. */
    private class Estimate(val pos: Vec, val dir: Double?, val floor: Boolean, val spread: Double, val distance: Double)

    private fun estimate(list: Collection<MarkerSight>): Estimate? {
        if (list.isEmpty()) return null
        fun mid(v: List<Double>) = v.sorted()[v.size / 2]
        val rough = Vec(mid(list.map { it.pos.x }), mid(list.map { it.pos.y }), mid(list.map { it.pos.z }))
        val floor = list.count { it.floor } * 2 > list.size
        return Estimate(
            cross(list) ?: rough, direction(list.filter { it.distance <= YAW_DISTANCE && it.floor == floor }), floor,
            mid(list.map { (it.pos - rough).length }), mid(list.map { it.distance })
        )
    }

    /**
     * Місце мітки за напрямками на неї з різних боків. Відстань за розміром квадрата хибна, якщо
     * мітку надруковано трохи меншою, а напрямок точний завжди.
     */
    private fun cross(list: Collection<MarkerSight>): Vec? {
        if (list.any { it.eye == null }) return null
        val m = Array(3) { DoubleArray(4) }
        for (s in list) {
            val eye = s.eye!!
            val r = s.pos - eye
            val far = r.length
            if (far < 0.1) continue
            val d = doubleArrayOf(r.x / far, r.y / far, r.z / far)
            val at = doubleArrayOf(s.pos.x, s.pos.y, s.pos.z)
            val side = 1 / ((0.006 + 0.004 * far) * (0.006 + 0.004 * far))
            val deep = 1 / ((0.02 + 0.07 * far) * (0.02 + 0.07 * far))
            for (i in 0..2) for (j in 0..2) {
                val w = side * ((if (i == j) 1.0 else 0.0) - d[i] * d[j]) + deep * d[i] * d[j]
                m[i][j] += w
                m[i][3] += w * at[j]
            }
        }
        for (i in 0..2) {
            if (abs(m[i][i]) < 1e-9) return null
            for (k in 0..2) if (k != i) {
                val f = m[k][i] / m[i][i]
                for (j in i..3) m[k][j] -= f * m[i][j]
            }
        }
        return Vec(m[0][3] / m[0][0], m[1][3] / m[1][1], m[2][3] / m[2][2])
    }

    /**
     * Куди дивиться мітка. Кожен погляд дає два можливі напрямки: справжній і дзеркальний. Справжній
     * з різних місць той самий, а дзеркальний щоразу інший, тому береться той, на якому сходяться всі.
     * null - поки дивимось з одного боку, вибрати не можна: краще зачекати, ніж повернути карту не туди.
     */
    private fun direction(list: List<MarkerSight>): Double? {
        if (list.size < KNOWN_SIGHTS) return null
        fun support(a: Double) = list.sumOf { s ->
            fun hit(b: Double, w: Double) = w * exp(-(wrapAngle(a - b) / 0.12).let { it * it })
            maxOf(hit(s.dir, s.better / (1 + s.better)), s.twin?.let { hit(it, 1 / (1 + s.better)) } ?: hit(s.dir, 1.0))
        }
        val all = list.flatMap { listOfNotNull(it.dir, it.twin) }
        val best = all.maxByOrNull { support(it) } ?: return null
        val score = support(best)
        // дзеркальний напрямок є, а дивились лише з одного боку: розрізнити їх нема чим
        val base = list.last().let { s -> s.eye?.let { (it - s.pos).azimuth } }
        if (base != null && list.count { it.twin != null && abs(wrapAngle(it.dir - it.twin)) > 0.3 } > list.size / 3) {
            val looks = list.mapNotNull { s -> s.eye?.let { wrapAngle((it - s.pos).azimuth - base) } }
            if (looks.max() - looks.min() < 0.2) return null
        }
        val rival = all.filter { abs(wrapAngle(it - best)) > 0.3 }.maxOfOrNull { support(it) } ?: 0.0
        if (score < list.size * 0.3 || rival > score * 0.72) return null
        // середнє з тих, що зійшлись
        var x = 0.0
        var z = 0.0
        for (s in list) for (b in listOfNotNull(s.dir, s.twin)) if (abs(wrapAngle(b - best)) < 0.2) {
            x += sin(b)
            z += cos(b)
        }
        return atan2(x, z)
    }

    /** Коли і за чим карту востаннє прив'язано до кімнати. */
    var boundMs = 0L
        private set
    var boundBy = ""
        private set
    private var firstMs = 0L
    private var photoMs = -60_000L
    private var photoAt = Vec(0.0, 0.0, 0.0)

    /** Щойно стали за фото кута і ще поруч: точніше вже ніхто не скаже. Далі - знову стіни й мітки. */
    private fun nearPhoto(now: Long) = now - photoMs < 60_000 && camera.floorDistance(photoAt) < 1.2

    /** Чи час прив'язувати знову: відразу після запуску, а далі раз на 10 секунд. */
    private fun due(now: Long) = !located || now - firstMs < SETTLE_MS || now - boundMs >= BIND_MS

    private fun bound(now: Long, by: String) {
        if (!located || boundMs == 0L) firstMs = now
        located = true
        boundMs = now
        boundBy = by
    }

    private fun align(now: Long) {
        if (!due(now)) return                       // між прив'язками лише збираємо погляди на мітку
        val settling = !located || boundMs == 0L || now - firstMs < SETTLE_MS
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
            if (!located) {
                if (turns.isEmpty()) return            // поворот ще ненадійний
                yaw + turns.first()
            } else if (turns.isEmpty() || proven || steady) yaw  // поворот, перевірений самою кімнатою, точніший за мітку
            else {
                val t = turns.sumOf { sin(it) }.let { s -> atan2(s, turns.sumOf { cos(it) }) }
                // одна мітка міряє поворот грубо, тому міняємо частину; велика різниця має повторитись
                if (abs(t) < 0.35) yaw + t * (if (settling) 0.1 else 0.5)
                else if (fresh.maxOf { f -> sights[f.first.id]?.count { now - it.ms < 5000 } ?: 0 } >= JUMP_TIMES) yaw + t
                else return
            }
        }
        // місце - за мітками, які видно зараз, ближчі важать більше
        var sum = Vec(0.0, 0.0, 0.0)
        var weights = 0.0
        for ((m, e) in fresh) {
            val w = 1 / (0.3 + e.distance * e.distance)
            sum += (m.pos - (e.pos * scale).turned(newYaw)) * w
            weights += w
        }
        val newShift = sum * (1 / weights)

        val before = position
        val target = (camera * scale).turned(newYaw) + newShift
        val jump = before.floorDistance(target)
        // під час сканування дрібну різницю не чіпаємо: мітка міряє її грубше за сам ARCore, а сітка розмазалась би
        if (steady && located && !settling && jump < 0.08) {
            bound(now, fresh.minByOrNull { it.second.distance }!!.first.name)
            return
        }
        if (located && !settling && jump < 0.5 && nearPhoto(now)) {
            // фото кута точніше за мітку: виправляємо не карту, а саму мітку
            for ((m, e) in fresh) if (e.distance < YAW_DISTANCE && m.pos.floorDistance(toMap(e.pos)) > 0.03 && (sights[m.id]?.size ?: 0) >= 10) {
                m.pos = toMap(e.pos)
                refined = true
            }
            return
        }
        val k = when {
            !located -> 1.0
            jump > JUMP -> if (++jumps >= JUMP_TIMES) 1.0 else return
            settling -> 0.25
            else -> 0.8
        }
        jumps = 0
        if (located) correction = jump
        if (jump > JUMP) path.clear()                     // слід до стрибка вже не про ці місця
        bound(now, fresh.minByOrNull { it.second.distance }!!.first.name)
        yaw = wrapAngle(yaw + wrapAngle(newYaw - yaw) * k)
        place(before + (target - before) * k)
    }

    /** Ставить телефон у це місце карти; висоту тримає підлога. */
    private fun place(at: Vec) {
        val s = at - (camera * scale).turned(yaw)
        val map = floorY
        val world = worldFloor
        shift = if (map != null && world != null) Vec(s.x, map - world * scale, s.z) else s
    }

    /** Іде сканування: одна мітка не повинна повертати карту посеред нього. */
    var steady = false

    /** Місце підтверджено формою кімнати, а не лише міткою. */
    var proven = false
        private set

    /**
     * Місце за формою кімнати: world -> карта це поворот turn і зсув x, z. Малу різницю поправляємо
     * плавно, велику - відразу. Мітки, які видно, звіряємо: неправильно записані виправляємо.
     */
    fun byRoom(turn: Double, x: Double, z: Double, now: Long, by: String = "стіни"): List<MapMarker> {
        val photo = by != "стіни"
        val before = position
        val target = (camera * scale).turned(turn) + Vec(x, 0.0, z)
        val off = before.floorDistance(target)
        val angle = wrapAngle(turn - yaw)
        val big = !located || off > 0.35 || abs(angle) > 0.14
        if (!big && !photo && (!due(now) || nearPhoto(now))) {                          // усе сходиться: чекаємо наступної прив'язки
            proven = true
            return emptyList()
        }
        val k = if (big) 1.0 else if (now - firstMs < SETTLE_MS) 0.4 else 0.8
        yaw = wrapAngle(yaw + angle * k)
        place(Vec(before.x + (target.x - before.x) * k, before.y, before.z + (target.z - before.z) * k))
        if (located) correction = off
        if (off > 0.35) path.clear()
        bound(now, by)
        if (photo) {
            photoMs = now
            photoAt = camera
        }
        proven = true
        jumps = 0
        val moved = ArrayList<MapMarker>()
        for ((id, list) in sights) {
            val m = markers[id] ?: continue
            if (list.size < KNOWN_SIGHTS || now - list.last().ms > 4000) continue
            val e = estimate(list) ?: continue
            val at = (e.pos * scale).turned(turn) + Vec(x, shift.y, z)
            // кут у карті міг бути записаний дзеркальним
            e.dir?.let { m.dir = wrapAngle(it + turn) }
            if (m.pos.floorDistance(at) > 0.3) moved += m
            if (m.pos.floorDistance(at) > 0.03) m.pos = at
        }
        return moved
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
