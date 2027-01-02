package com.example.gyroremote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.opengl.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private const val WHITE = 0xFFFFFFFF.toInt()
private const val SHADE = 0xB0000000.toInt()
private const val GREEN = 0xFF2ECC71.toInt()
private const val BLUE = 0xFF4DA3FF.toInt()
private const val ORANGE = 0xFFFF9F43.toInt()
private const val GREY = 0xFF9AA0A6.toInt()
private const val LINE = 0xFF1E88FF.toInt()
private const val RED = 0xFFFF3B30.toInt()
private const val YELLOW = 0xFFFFCC00.toInt()

/** Що людина зараз малює пальцем. */
enum class Edit { NONE, LOOP, PARK, ROOM }

/** Усе, що малюється поверх відео: мітки, точки, стрілка, синій периметр і смужки парктроніка. */
@SuppressLint("ClickableViewAccessibility")
class RoomOverlay(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 15 * d
        color = WHITE
    }
    private val path = Path()

    private var tracker: RoomTracker? = null
    private var target: MapPoint? = null
    private val sights = HashMap<Int, MarkerSight>()
    private var eye: Eye? = null

    /** Звідки й куди дивиться камера: усе, щоб перейти від світу до екрана і назад. */
    class Eye(
        val viewProjection: FloatArray, val inverse: FloatArray,
        val tx: Double, val ty: Double, val pitch: Double
    )

    var edit = Edit.NONE
        set(v) {
            field = v
            finger.clear()
            held = -1
            invalidate()
        }

    /** Лінія, якою поїде робот; стрілки показують напрямок. */
    var route: Loop? = null

    var park: ParkLines? = null
    var symmetric = true
    var redCm = 40
    var yellowCm = 100

    /** Номер мітки-щупа: вона переставна й на карту не пишеться. */
    var probe = -1

    /** Висота кнопок унизу екрана, пікселі. */
    var buttons = 0

    /** Найнижче місце екрана, не закрите кнопками, 0..1. */
    val lowest get() = 1 - buttons / (if (height > 0) height else resources.displayMetrics.heightPixels).toFloat()

    /** 0 - чисто, 1 - у жовтій зоні, 2 - у червоній. */
    var zone = 0

    /** Торкнулись підлоги: місця на карті в порядку руху пальця. Одна точка - це кут. */
    var onFloor: (List<Vec>) -> Unit = {}
    var onPark: () -> Unit = {}

    /** 3D-кімната: пальцем крутимо (зсув у радіанах), двома - ближче й далі. */
    var onOrbit: (Double, Double, Double) -> Unit = { _, _, _ -> }
    private var lastX = 0f
    private var lastY = 0f
    private var lastFinger = -1
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(g: ScaleGestureDetector): Boolean {
            onOrbit(0.0, 0.0, (1 / g.scaleFactor).toDouble())
            return true
        }
    })

    private val finger = ArrayList<Pair<Float, Float>>()
    private var held = -1

    fun show(tracker: RoomTracker, target: MapPoint?, seen: Collection<MarkerSight>, eye: Eye?) {
        this.tracker = tracker
        this.target = target
        sights.clear()
        seen.forEach { sights[it.id] = it }
        this.eye = eye
        invalidate()
    }

    private fun project(world: Vec): Pair<Float, Float>? {
        val e = eye ?: return null
        val out = FloatArray(4)
        Matrix.multiplyMV(
            out, 0, e.viewProjection, 0,
            floatArrayOf(world.x.toFloat(), world.y.toFloat(), world.z.toFloat(), 1f), 0
        )
        if (out[3] < 0.05f) return null                     // позаду камери
        return (out[0] / out[3] + 1) / 2 * width to (1 - out[1] / out[3]) / 2 * height
    }

    private fun floorAt(x: Float, y: Float): Vec? {
        val e = eye ?: return null
        val t = tracker ?: return null
        fun back(depth: Float): Vec {
            val out = FloatArray(4)
            Matrix.multiplyMV(out, 0, e.inverse, 0, floatArrayOf(x / width * 2 - 1, 1 - y / height * 2, depth, 1f), 0)
            return Vec((out[0] / out[3]).toDouble(), (out[1] / out[3]).toDouble(), (out[2] / out[3]).toDouble())
        }
        val near = back(-1f)
        return t.floorHit(near, back(1f) - near)
    }

    /** Чотири точки там, де на підлозі справді red і yellow метрів від телефона. null - підлоги ще не видно. */
    fun floorSpots(half: Double, red: Double, yellow: Double): ParkLines? {
        val t = tracker ?: return null
        val e = eye ?: return null
        val floor = t.floorY ?: return null
        if (!t.located || width == 0) return null
        val p = t.position
        val f = Vec(sin(t.heading), 0.0, cos(t.heading))
        val right = Vec(-f.z, 0.0, f.x)
        fun at(ahead: Double, side: Double): Spot? =
            project(t.toWorld(Vec(p.x, floor, p.z) + f * ahead + right * side))?.let { (x, y) -> Spot(x / width, y / height) }
        val fl = at(yellow, -half) ?: return null
        val fr = at(yellow, half) ?: return null
        // червона смужка часто нижче за край кадру: тоді ставимо її по краю, на тій самій боковій лінії
        fun near(side: Double): Spot {
            var d = red
            while (d < yellow) {
                val s = at(d, side)
                if (s != null && s.y <= lowest - 0.02f) return s
                d += 0.02
            }
            return at(yellow, side) ?: fl
        }
        return ParkLines(near(-half), near(half), fl, fr, e.pitch)
    }

    /** Смужки з поправкою на нахил робота. */
    private fun parkSpots(): List<Pair<Float, Float>> {
        val p = park ?: return emptyList()
        val e = eye
        val from = p.pitch
        return p.spots.map {
            val s = if (e != null && from != null && edit != Edit.PARK) ParkLines.tilted(it, e.pitch - from, e.tx, e.ty) else it
            s.x * width to s.y * height
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (edit) {
            Edit.NONE -> return false
            Edit.LOOP -> when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    finger.clear()
                    finger += event.x to event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val (x, y) = finger.lastOrNull() ?: return true
                    if (hypot(event.x - x, event.y - y) > 8 * d) finger += event.x to event.y
                }
                MotionEvent.ACTION_UP -> {
                    val touched = finger.mapNotNull { (x, y) -> floorAt(x, y) }
                    finger.clear()
                    onFloor(touched)
                }
                MotionEvent.ACTION_CANCEL -> finger.clear()
            }
            Edit.ROOM -> {
                pinch.onTouchEvent(event)
                if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1 && !pinch.isInProgress && event.getPointerId(0) == lastFinger) {
                    onOrbit((lastX - event.x) / (60.0 * d), (event.y - lastY) / (90.0 * d), 1.0)
                }
                lastFinger = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
            }
            Edit.PARK -> {
                val p = park ?: return true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> held = p.spots.withIndex()
                        .map { (i, s) -> i to hypot(s.x * width - event.x, s.y * height - event.y) }
                        .filter { it.second < 60 * d }.minByOrNull { it.second }?.first ?: -1
                    MotionEvent.ACTION_MOVE -> if (held >= 0) p.move(held, Spot(event.x / width, event.y / height), symmetric, lowest)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (held >= 0) {
                            p.pitch = eye?.pitch
                            onPark()
                        }
                        held = -1
                    }
                }
            }
        }
        invalidate()
        return true
    }

    private fun tag(c: Canvas, s: String, x: Float, y: Float, color: Int) {
        val w = text.measureText(s) + 16 * d
        val left = (x - w / 2).coerceIn(0f, max(0f, width - w))
        fill.color = SHADE
        c.drawRoundRect(left, y, left + w, y + 28 * d, 6 * d, 6 * d, fill)
        fill.color = color
        c.drawRoundRect(left, y, left + 4 * d, y + 28 * d, 2 * d, 2 * d, fill)
        c.drawText(s, left + 9 * d, y + 19 * d, text)
    }

    override fun onDraw(canvas: Canvas) {
        if (edit != Edit.ROOM) drawPark(canvas)
        val t = tracker ?: return
        if (eye == null) return
        if (t.located) drawLoop(canvas, t)
        if (edit == Edit.ROOM) drawRoom(canvas, t)
        for (s in sights.values) {
            val (x, y) = project(s.pos) ?: continue
            stroke.strokeWidth = 3 * d
            stroke.color = GREEN
            canvas.drawCircle(x, y, 10 * d, stroke)
            val name = t.markers[s.id]?.name ?: if (s.id == probe) "щуп" else "нова ${s.id}"
            tag(canvas, String.format(Locale.US, "%s  %.1f м", name, s.distance), x, y + 16 * d, GREEN)
        }
        if (!t.located) return
        for (p in t.points) {
            val (x, y) = project(t.toWorld(p.pos)) ?: continue
            fill.color = if (p === target) ORANGE else BLUE
            canvas.drawCircle(x, y, 8 * d, fill)
            tag(canvas, String.format(Locale.US, "%s  %.1f м", p.name, t.position.floorDistance(p.pos)), x, y + 12 * d, fill.color)
        }
        if (edit == Edit.NONE) target?.let { drawArrow(canvas, t.guideTo(it.pos)) }
    }

    private fun drawLoop(c: Canvas, t: RoomTracker) {
        val floor = t.floorY
        fun on(p: Vec) = project(t.toWorld(if (floor == null) p else Vec(p.x, floor, p.z)))
        val r = route
        // коротенькі відрізки: те, що позаду камери, просто пропускаємо
        val line: List<Vec> = if (r != null) (0..(r.length / 0.1).toInt()).map { r.at(it * 0.1) } else t.loop
        path.reset()
        var open = false
        for (p in line) {
            val s = on(p)
            if (s == null) open = false
            else if (open) path.lineTo(s.first, s.second)
            else {
                path.moveTo(s.first, s.second)
                open = true
            }
        }
        stroke.color = 0x90001030.toInt()
        stroke.strokeWidth = 9 * d
        c.drawPath(path, stroke)
        stroke.color = LINE
        stroke.strokeWidth = 5 * d
        c.drawPath(path, stroke)
        if (r != null) {                                     // стрілки напрямку кожні 80 см
            var s = 0.4
            while (s < r.length) {
                val a = on(r.at(s - 0.07))
                val b = on(r.at(s + 0.07))
                if (a != null && b != null) chevron(c, a, b)
                s += 0.8
            }
        }
        if (edit == Edit.LOOP) {
            for (p in t.loop) on(p)?.let { (x, y) ->
                fill.color = WHITE
                c.drawCircle(x, y, 8 * d, fill)
                fill.color = LINE
                c.drawCircle(x, y, 6 * d, fill)
            }
            if (finger.size > 1) {
                path.reset()
                finger.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
                stroke.color = WHITE
                stroke.strokeWidth = 3 * d
                c.drawPath(path, stroke)
            }
        }
    }

    /** У 3D-кімнаті: мітки з карти й сам робот. */
    private fun drawRoom(c: Canvas, t: RoomTracker) {
        for (m in t.markers.values) project(t.toWorld(m.pos))?.let { (x, y) ->
            fill.color = GREEN
            c.drawRect(x - 5 * d, y - 5 * d, x + 5 * d, y + 5 * d, fill)
            tag(c, m.name, x, y + 10 * d, GREEN)
        }
        if (!t.located) return
        val p = t.position
        val f = Vec(sin(t.heading), 0.0, cos(t.heading))
        val side = Vec(-f.z, 0.0, f.x)
        val a = project(t.toWorld(p + f * 0.3)) ?: return
        val l = project(t.toWorld(p - f * 0.15 - side * 0.15)) ?: return
        val r = project(t.toWorld(p - f * 0.15 + side * 0.15)) ?: return
        path.reset()
        path.moveTo(a.first, a.second)
        path.lineTo(l.first, l.second)
        path.lineTo(r.first, r.second)
        path.close()
        fill.color = WHITE
        c.drawPath(path, fill)
    }

    private fun chevron(c: Canvas, a: Pair<Float, Float>, b: Pair<Float, Float>) {
        val dx = b.first - a.first
        val dy = b.second - a.second
        val len = hypot(dx, dy)
        if (len < 2) return
        val k = 8 * d / len
        stroke.color = WHITE
        stroke.strokeWidth = 2.5f * d
        c.drawLine(b.first, b.second, b.first - (dx + dy) * k, b.second - (dy - dx) * k, stroke)
        c.drawLine(b.first, b.second, b.first - (dx - dy) * k, b.second - (dy + dx) * k, stroke)
    }

    private fun drawPark(c: Canvas) {
        val s = parkSpots()
        if (s.size != 4) return
        val (nl, nr, fl, fr) = s
        fun line(a: Pair<Float, Float>, b: Pair<Float, Float>, color: Int, width: Float) {
            stroke.color = color
            stroke.strokeWidth = width * d
            c.drawLine(a.first, a.second, b.first, b.second, stroke)
        }
        if (zone > 0) {                                      // підсвічуємо смугу, коли там щось є
            path.reset()
            path.moveTo(nl.first, nl.second)
            path.lineTo(fl.first, fl.second)
            path.lineTo(fr.first, fr.second)
            path.lineTo(nr.first, nr.second)
            path.close()
            fill.color = if (zone == 2) 0x55FF3B30 else 0x40FFCC00
            c.drawPath(path, fill)
        }
        line(nl, fl, GREEN, 4f)
        line(nr, fr, GREEN, 4f)
        line(fl, fr, YELLOW, 4f)
        line(nl, nr, RED, 5f)
        tag(c, "$yellowCm см", (fl.first + fr.first) / 2, fl.second.coerceAtMost(fr.second) - 32 * d, YELLOW)
        tag(c, "$redCm см", (nl.first + nr.first) / 2, nl.second.coerceAtMost(nr.second) - 32 * d, RED)
        if (edit == Edit.PARK) s.forEachIndexed { i, (x, y) ->
            fill.color = SHADE
            c.drawCircle(x, y, 20 * d, fill)
            stroke.color = if (i < 2) RED else YELLOW
            stroke.strokeWidth = (if (i == held) 5 else 3) * d
            c.drawCircle(x, y, 20 * d, stroke)
            fill.color = WHITE
            c.drawCircle(x, y, 4 * d, fill)
        }
    }

    private fun drawArrow(c: Canvas, g: RoomTracker.Guide) {
        val x = width / 2f
        val y = height * 0.55f
        val r = 40 * d
        fill.color = SHADE
        c.drawCircle(x, y, r * 1.35f, fill)
        if (g.distance < 0.3) {
            stroke.color = GREEN
            stroke.strokeWidth = 3 * d
            c.drawCircle(x, y, r * 0.6f, stroke)
            return
        }
        c.save()
        c.rotate(-Math.toDegrees(g.turn).toFloat(), x, y)
        path.reset()
        path.moveTo(x, y - r)
        path.lineTo(x + r * 0.65f, y + r * 0.7f)
        path.lineTo(x, y + r * 0.35f)
        path.lineTo(x - r * 0.65f, y + r * 0.7f)
        path.close()
        fill.color = ORANGE
        c.drawPath(path, fill)
        c.restore()
    }
}

/** Карта кімнати, вигляд зверху. Клітинка - 1 метр. На великій карті кути периметра можна тягнути. */
@SuppressLint("ClickableViewAccessibility")
class RoomMapView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = WHITE
        setShadowLayer(3 * d, 0f, 0f, 0xFF000000.toInt())      // читається і поверх ліній
    }
    private val path = Path()
    private var tracker: RoomTracker? = null
    private var target: MapPoint? = null
    var route: Loop? = null

    /** Кути периметра можна ставити й тягнути. */
    var editing = false
    var onEdited: () -> Unit = {}

    private var held = -1
    private var moved = false
    private var scale = 1f
    private var midX = 0.0
    private var midZ = 0.0

    private fun sx(x: Double) = width / 2f + ((x - midX) * scale).toFloat()
    private fun sy(z: Double) = height / 2f + ((z - midZ) * scale).toFloat()

    fun show(tracker: RoomTracker, target: MapPoint?) {
        this.tracker = tracker
        this.target = target
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val t = tracker
        if (!editing || t == null || width < 260 * d || !t.located) return super.onTouchEvent(event)
        val at = Vec((event.x - width / 2f) / scale + midX, t.floorY ?: 0.0, (event.y - height / 2f) / scale + midZ)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                moved = false
                held = t.loop.indices.minByOrNull { t.loop[it].floorDistance(at) }
                    ?.takeIf { t.loop[it].floorDistance(at) * scale < 26 * d } ?: -1
            }
            MotionEvent.ACTION_MOVE -> {
                moved = true
                if (held >= 0) t.loop[held] = at
            }
            MotionEvent.ACTION_UP -> {
                if (held < 0 && !moved) t.loop += at          // торкнулись порожнього місця - новий кут
                held = -1
                onEdited()
            }
            MotionEvent.ACTION_CANCEL -> held = -1
        }
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xD0151515.toInt())
        val t = tracker ?: return
        val big = width > 260 * d
        text.textSize = (if (big) 14 else 10) * d
        if (!t.located) {
            canvas.drawText("Покажи мітку", 8 * d, height / 2f, text)
            return
        }
        val me = t.position
        if (held < 0) {                                  // поки тягнемо кут, карта стоїть на місці
            val all = t.markers.values.map { it.pos } + t.points.map { it.pos } + t.path + t.loop + me
            val minX = all.minOf { it.x }
            val maxX = all.maxOf { it.x }
            val minZ = all.minOf { it.z }
            val maxZ = all.maxOf { it.z }
            val edge = (if (editing) 44 else 22) * d
            scale = min(
                (width - 2 * edge) / max(2.0, maxX - minX),
                (height - 2 * edge) / max(2.0, maxZ - minZ)
            ).toFloat()
            midX = (minX + maxX) / 2
            midZ = (minZ + maxZ) / 2
        }

        line.color = 0xFF5A5A5A.toInt()
        line.strokeWidth = d
        var gx = Math.floor(midX - width / 2.0 / scale)
        while (sx(gx) < width) {
            canvas.drawLine(sx(gx), 0f, sx(gx), height.toFloat(), line)
            gx += 1
        }
        var gz = Math.floor(midZ - height / 2.0 / scale)
        while (sy(gz) < height) {
            canvas.drawLine(0f, sy(gz), width.toFloat(), sy(gz), line)
            gz += 1
        }

        if (t.path.size > 1) {
            path.reset()
            t.path.forEachIndexed { i, p -> if (i == 0) path.moveTo(sx(p.x), sy(p.z)) else path.lineTo(sx(p.x), sy(p.z)) }
            line.color = GREY
            line.strokeWidth = 2 * d
            canvas.drawPath(path, line)
        }
        val loop = route?.points ?: t.loop
        if (loop.size > 1) {
            path.reset()
            loop.forEachIndexed { i, p -> if (i == 0) path.moveTo(sx(p.x), sy(p.z)) else path.lineTo(sx(p.x), sy(p.z)) }
            if (route != null) path.close()
            line.color = LINE
            line.strokeWidth = 3 * d
            canvas.drawPath(path, line)
        }
        if (editing) for (p in t.loop) {
            fill.color = WHITE
            canvas.drawCircle(sx(p.x), sy(p.z), (if (big) 9 else 4) * d, fill)
            fill.color = LINE
            canvas.drawCircle(sx(p.x), sy(p.z), (if (big) 7 else 3) * d, fill)
        }
        target?.let {
            line.color = ORANGE
            canvas.drawLine(sx(me.x), sy(me.z), sx(it.pos.x), sy(it.pos.z), line)
        }
        for (m in t.markers.values) {
            val x = sx(m.pos.x)
            val y = sy(m.pos.z)
            fill.color = GREEN
            canvas.drawRect(x - 4 * d, y - 4 * d, x + 4 * d, y + 4 * d, fill)
            if (!m.floor) {                            // риска показує, куди дивиться мітка
                line.color = GREEN
                canvas.drawLine(
                    x, y, x + (Math.sin(m.dir) * 12 * d).toFloat(), y + (Math.cos(m.dir) * 12 * d).toFloat(), line
                )
            }
            if (big) canvas.drawText(m.name, x - 6 * d, y + 20 * d, text)   // під міткою, щоб не зливалось із точками
        }
        for (p in t.points) {
            fill.color = if (p === target) ORANGE else BLUE
            canvas.drawCircle(sx(p.pos.x), sy(p.pos.z), 5 * d, fill)
            canvas.drawText(p.name, sx(p.pos.x) + 7 * d, sy(p.pos.z) + 4 * d, text)
        }
        // телефон: трикутник, що дивиться вперед
        canvas.save()
        canvas.translate(sx(me.x), sy(me.z))
        canvas.rotate(180 - Math.toDegrees(t.heading).toFloat())
        path.reset()
        path.moveTo(0f, -11 * d)
        path.lineTo(7 * d, 8 * d)
        path.lineTo(-7 * d, 8 * d)
        path.close()
        fill.color = WHITE
        canvas.drawPath(path, fill)
        canvas.restore()
        t.north?.let { n ->                               // північ: куди показує стрілка на краю карти
            val x = width / 2f + (Math.sin(n) * (width / 2f - 12 * d)).toFloat()
            val y = height / 2f + (Math.cos(n) * (height / 2f - 12 * d)).toFloat()
            canvas.drawText("Пн", x - 8 * d, y + 5 * d, text)
        }
        if (big) canvas.drawText("Клітинка 1 м", 8 * d, height - 8 * d, text)
    }
}
