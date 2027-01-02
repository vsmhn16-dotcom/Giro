package com.example.gyroremote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.opengl.Matrix
import android.os.SystemClock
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
private const val MAGENTA = 0xFFFF2BD6.toInt()

/** На скільки приціл ласо вищий за палець, dp, і скільки триває підйом стіни. */
private const val AIM = 64
private const val RISE_MS = 600L

/** Що людина зараз малює пальцем. */
enum class Edit { NONE, LOOP, PARK, ROOM, LINES }

/** Горизонтальний напрямок від лінії до людини: з того боку підлога. */
private fun toward(a: Vec, b: Vec, me: Vec): Vec {
    val u = Vec(b.x - a.x, 0.0, b.z - a.z)
    if (u.length < 1e-6) return Vec(0.0, 0.0, 0.0)
    val n = Vec(u.z, 0.0, -u.x) * (1 / u.length)
    return if ((me - a).dot(n) < 0) n * -1.0 else n
}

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

    /** Лінії кімнати: намальовані й знайдені в сітці; fit - поправка під відео. */
    var edges: List<Edge> = emptyList()
    var caught: Set<Edge> = emptySet()
    var fit = Fit()

    /** Що малює палець у режимі ліній: вертикальний кут чи край підлоги. */
    var drawUpright = false
    var onLine: (Edge?) -> Unit = {}

    /** Магнітне ласо: приціл трохи вище за палець, щоб було видно край підлоги. */
    var lasso = false
    var onLasso: (Boolean) -> Unit = {}                      // true - палець торкнувся, false - відпустили
    var lassoTrail: List<Vec> = emptyList()
    var lassoStrong = false
    private var lassoSince = 0L

    /** Місце на підлозі під прицілом, як його видно зараз. null - палець відпущено або там не підлога. */
    fun lassoAim(): Vec? = finger.lastOrNull()?.takeIf { lasso && edit == Edit.LINES }?.let { floorAt(it.first, it.second - AIM * d) }

    /** Стіни, які щойно виросли: від якої миті малюємо підйом. */
    private var rising: List<Edge> = emptyList()
    private var risingHigh = 1.0
    private var risingMs = 0L

    fun rise(all: List<Edge>, high: Double) {
        rising = all
        risingHigh = high
        risingMs = SystemClock.uptimeMillis()
        invalidate()
    }

    private fun drawRising(c: Canvas, t: RoomTracker) {
        if (rising.isEmpty()) return
        val ms = SystemClock.uptimeMillis() - risingMs
        if (ms > RISE_MS + 500) {
            rising = emptyList()
            return
        }
        val k = (ms / RISE_MS.toDouble()).coerceIn(0.0, 1.0).let { 1 - (1 - it) * (1 - it) }
        fill.color = 0x88B57BFF.toInt()
        for (e in rising) {
            val up = Vec(0.0, risingHigh * k, 0.0)
            val spots = listOf(e.a, e.b, e.b + up, e.a + up).map { project(t.toWorld(fit.of(it))) ?: return@map null }
            if (spots.any { it == null }) continue
            path.reset()
            spots.forEachIndexed { i, s -> if (i == 0) path.moveTo(s!!.first, s.second) else path.lineTo(s!!.first, s.second) }
            path.close()
            c.drawPath(path, fill)
        }
        postInvalidateOnAnimation()
    }

    private fun drawLasso(c: Canvas, t: RoomTracker) {
        if (!lasso || edit != Edit.LINES) return
        path.reset()
        var open = false
        for (p in lassoTrail) {
            val s = project(t.toWorld(fit.of(p)))
            if (s == null) open = false
            else if (open) path.lineTo(s.first, s.second)
            else {
                path.moveTo(s.first, s.second)
                open = true
            }
        }
        stroke.strokeWidth = 4 * d
        stroke.color = YELLOW
        c.drawPath(path, stroke)
        val (x, y) = finger.lastOrNull() ?: return
        val cy = y - AIM * d
        stroke.strokeWidth = 2 * d
        stroke.color = if (lassoStrong) GREEN else WHITE
        c.drawCircle(x, cy, 16 * d, stroke)
        c.drawLine(x - 24 * d, cy, x - 8 * d, cy, stroke)
        c.drawLine(x + 8 * d, cy, x + 24 * d, cy, stroke)
        c.drawLine(x, cy - 24 * d, x, cy - 8 * d, stroke)
        c.drawLine(x, cy + 8 * d, x, cy + 24 * d, stroke)
        // куди магніт притягнув
        lassoTrail.lastOrNull()?.let { project(t.toWorld(fit.of(it))) }?.let { (u, v) ->
            fill.color = if (lassoStrong) GREEN else WHITE
            c.drawCircle(u, v, 5 * d, fill)
        }
    }

    /** Торкнулись лінії, не малюючи: її можна стерти. */
    var onTouched: (Edge) -> Unit = {}

    private fun lineAt(x: Float, y: Float): Edge? {
        val t = tracker ?: return null
        var best = 24 * d
        var found: Edge? = null
        for (e in edges) for (k in 0..24) {
            val (u, v) = project(t.toWorld(fit.of(e.a + (e.b - e.a) * (k / 24.0)))) ?: continue
            val far = hypot(u - x, v - y)
            if (far < best) {
                best = far
                found = e
            }
        }
        return found
    }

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

    /** Кут периметра, який тягнемо або вибрали. */
    private var corner = -1
    var picked: Vec? = null
    var onPick: (Vec?) -> Unit = {}
    var onLoopMoved: () -> Unit = {}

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

    /** Промінь з камери крізь точку екрана, у світі ARCore. */
    private fun ray(x: Float, y: Float): Pair<Vec, Vec>? {
        val e = eye ?: return null
        fun back(depth: Float): Vec {
            val out = FloatArray(4)
            Matrix.multiplyMV(out, 0, e.inverse, 0, floatArrayOf(x / width * 2 - 1, 1 - y / height * 2, depth, 1f), 0)
            return Vec((out[0] / out[3]).toDouble(), (out[1] / out[3]).toDouble(), (out[2] / out[3]).toDouble())
        }
        val near = back(-1f)
        return near to back(1f) - near
    }

    private fun floorAt(x: Float, y: Float): Vec? {
        val (from, to) = ray(x, y) ?: return null
        return tracker?.floorHit(from, to)
    }

    /** Перетворює рух пальця на лінію кімнати. null - палець був не на підлозі. */
    private fun lineOf(from: Pair<Float, Float>, to: Pair<Float, Float>): Edge? {
        val t = tracker ?: return null
        val me = t.position
        if (!drawUpright) {
            val a = fit.back(floorAt(from.first, from.second) ?: return null)
            val b = fit.back(floorAt(to.first, to.second) ?: return null)
            return Edge(a, b, false, toward(a, b, me))
        }
        // нижній кінець стоїть на підлозі, верхній - на тій самій прямовисній лінії
        val (low, high) = if (from.second > to.second) from to to else to to from
        val foot = floorAt(low.first, low.second) ?: return null
        var top = foot.y + 1.0                                // просто торкнулись: метр угору
        if (low.second - high.second > 24 * d) {
            val (o, r) = ray(high.first, high.second) ?: return null
            val eyeAt = t.toMap(o)
            val dir = t.frame.turn(r)
            val out = Vec(foot.x - eyeAt.x, 0.0, foot.z - eyeAt.z)
            val side = dir.x * out.x + dir.z * out.z
            if (side < 1e-6) return null
            top = eyeAt.y + dir.y * (out.x * out.x + out.z * out.z) / side
        }
        val q = fit.back(foot)
        return Edge(q, Vec(q.x, top.coerceIn(foot.y + 0.1, foot.y + 3.0), q.z), true)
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
                    val t = tracker
                    val floor = t?.floorY
                    corner = t?.loop?.indices?.mapNotNull { i ->
                        project(t.toWorld(t.loop[i].let { if (floor == null) it else Vec(it.x, floor, it.z) }))?.let { (x, y) -> i to hypot(x - event.x, y - event.y) }
                    }?.filter { it.second < 28 * d }?.minByOrNull { it.second }?.first ?: -1
                    if (corner >= 0 && t != null) onPick(t.loop[corner]) else finger += event.x to event.y
                }
                MotionEvent.ACTION_MOVE -> if (corner >= 0) {
                    val t = tracker
                    val at = floorAt(event.x, event.y)
                    if (t != null && at != null && corner < t.loop.size) {
                        t.loop[corner] = at
                        onPick(at)
                    }
                } else {
                    val (x, y) = finger.lastOrNull() ?: return true
                    if (hypot(event.x - x, event.y - y) > 8 * d) finger += event.x to event.y
                }
                MotionEvent.ACTION_UP -> if (corner >= 0) {
                    corner = -1
                    onLoopMoved()
                } else {
                    val touched = finger.mapNotNull { (x, y) -> floorAt(x, y) }
                    finger.clear()
                    onFloor(touched)
                }
                MotionEvent.ACTION_CANCEL -> finger.clear()
            }
            Edit.LINES -> if (lasso) when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    finger.clear()
                    finger += event.x to event.y
                    finger += event.x to event.y
                    lassoSince = event.eventTime
                    onLasso(true)
                }
                MotionEvent.ACTION_MOVE -> if (finger.size == 2) finger[1] = event.x to event.y
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (finger.size == 2) {
                    val (a, b) = finger[0] to finger[1]
                    finger.clear()
                    onLasso(false)
                    val tap = event.actionMasked == MotionEvent.ACTION_UP && event.eventTime - lassoSince < 250 && hypot(a.first - b.first, a.second - b.second) < 10 * d
                    if (tap) lineAt(b.first, b.second)?.let { onTouched(it) }
                }
            } else when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    finger.clear()
                    finger += event.x to event.y
                    finger += event.x to event.y
                }
                MotionEvent.ACTION_MOVE -> if (finger.size == 2) finger[1] = event.x to event.y
                MotionEvent.ACTION_UP -> if (finger.size == 2) {
                    val (a, b) = finger[0] to finger[1]
                    finger.clear()
                    val near = if (hypot(a.first - b.first, a.second - b.second) < 10 * d) lineAt(b.first, b.second) else null
                    if (near != null) onTouched(near) else onLine(lineOf(a, b))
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
        if (t.located) {
            drawRising(canvas, t)
            drawEdges(canvas, t)
            drawLasso(canvas, t)
        }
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

    /** Край підлоги - білий, вертикальний кут - рожевий. Лінії, знайдені самою сіткою, тонкі. */
    private fun drawEdges(c: Canvas, t: RoomTracker) {
        for (e in edges) {
            val seen = e in caught
            if (!e.drawn && !seen && edit != Edit.LINES) continue
            path.reset()
            var open = false
            val n = max(2, (e.length / 0.15).toInt())
            for (k in 0..n) {
                val s = project(t.toWorld(fit.of(e.a + (e.b - e.a) * (k.toDouble() / n))))
                if (s == null) open = false
                else if (open) path.lineTo(s.first, s.second)
                else {
                    path.moveTo(s.first, s.second)
                    open = true
                }
            }
            val wide = if (e.drawn) 4f else 2f
            stroke.color = 0xA0000000.toInt()
            stroke.strokeWidth = (wide + 3) * d
            c.drawPath(path, stroke)
            stroke.color = if (e.upright) MAGENTA else WHITE
            stroke.alpha = if (seen || edit == Edit.LINES && e.drawn) 255 else 150
            stroke.strokeWidth = wide * d
            c.drawPath(path, stroke)
        }
        if (edit == Edit.LINES && finger.size == 2 && !lasso) {
            stroke.color = if (drawUpright) MAGENTA else WHITE
            stroke.strokeWidth = 3 * d
            c.drawLine(finger[0].first, finger[0].second, finger[1].first, finger[1].second, stroke)
        }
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
                if (p == picked) {
                    stroke.color = ORANGE
                    stroke.strokeWidth = 3 * d
                    c.drawCircle(x, y, 15 * d, stroke)
                }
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

    /** Сітка, як її видно згори. */
    private var plan: Bitmap? = null
    private var planAt: Scan.Plan? = null
    private val planPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val frame = RectF()

    /** Лінії кімнати; lines - малюємо їх пальцем, upright - вертикальні кути. */
    var edges: List<Edge> = emptyList()
    var lines = false
    var upright = false
    var onLine: (Edge?) -> Unit = {}
    var onTouched: (Edge) -> Unit = {}
    private var from: Vec? = null
    private var to: Vec? = null

    fun showPlan(b: Bitmap?, p: Scan.Plan?) {
        plan = b
        planAt = p
        invalidate()
    }

    /** Кути периметра можна ставити й тягнути. */
    var editing = false
    var onEdited: () -> Unit = {}

    /** Вибраний кут периметра: його можна прибрати. */
    var picked: Vec? = null
    var onPick: (Vec?) -> Unit = {}

    private var held = -1
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var fingers = false                              // був другий палець: це масштаб, а не точка
    private var scale = 1f
    private var midX = 0.0
    private var midZ = 0.0
    private var fixed = false                                // велика карта не їздить сама під пальцем

    private val big get() = width > 260 * d
    private fun sx(x: Double) = width / 2f + ((x - midX) * scale).toFloat()
    private fun sy(z: Double) = height / 2f + ((z - midZ) * scale).toFloat()
    private fun mx(x: Float) = (x - width / 2f) / scale + midX
    private fun mz(y: Float) = (y - height / 2f) / scale + midZ

    fun show(tracker: RoomTracker, target: MapPoint?) {
        this.tracker = tracker
        this.target = target
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        fixed = false
    }

    /** Зближує карту, лишаючи на місці точку під пальцями. */
    private fun zoom(k: Float, x: Float, y: Float) {
        val px = mx(x)
        val pz = mz(y)
        scale = (scale * k).coerceIn(8 * d, 400 * d)
        midX = px - (x - width / 2f) / scale
        midZ = pz - (y - height / 2f) / scale
        fixed = true
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var fx = 0f
        private var fy = 0f
        override fun onScaleBegin(g: ScaleGestureDetector): Boolean {
            fx = g.focusX
            fy = g.focusY
            return true
        }

        override fun onScale(g: ScaleGestureDetector): Boolean {
            midX -= (g.focusX - fx) / scale
            midZ -= (g.focusY - fy) / scale
            fx = g.focusX
            fy = g.focusY
            zoom(g.scaleFactor, fx, fy)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    /** Кнопки просто на карті: ближче, далі, показати все. */
    private val keys = listOf("⤢", "−", "+")
    private fun keyX() = width - 28 * d
    private fun keyY(i: Int) = height - (30 + 50 * i) * d
    private fun key(x: Float, y: Float) = keys.indices.firstOrNull { Math.hypot((x - keyX()).toDouble(), (y - keyY(it)).toDouble()) < 26 * d }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val t = tracker
        if (t == null || !big || !t.located) return super.onTouchEvent(event)
        pinch.onTouchEvent(event)
        val at = Vec(mx(event.x), t.floorY ?: 0.0, mz(event.y))
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingers = false
                moved = false
                held = -1
                from = null
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                when (key(event.x, event.y)) {
                    0 -> fixed = false
                    1 -> zoom(0.7f, width / 2f, height / 2f)
                    2 -> zoom(1.4f, width / 2f, height / 2f)
                    else -> {
                        if (lines) {
                            from = at
                            to = at
                        } else if (editing) {
                            held = t.loop.indices.minByOrNull { t.loop[it].floorDistance(at) }?.takeIf { t.loop[it].floorDistance(at) * scale < 28 * d } ?: -1
                            if (held >= 0) onPick(t.loop[held])
                        }
                        invalidate()
                        return true
                    }
                }
                fingers = true                               // натиснули кнопку карти: далі цей дотик ні на що не впливає
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                fingers = true
                held = -1
                from = null
            }
            MotionEvent.ACTION_MOVE -> if (!fingers) {
                if (Math.hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > 8 * d) moved = true
                if (from != null) to = at
                else if (moved && held >= 0 && held < t.loop.size) {
                    t.loop[held] = at
                    onPick(at)
                } else if (moved) {                          // порожнє місце: возимо карту
                    midX -= (event.x - lastX) / scale
                    midZ -= (event.y - lastY) / scale
                    fixed = true
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP -> if (!fingers) {
                val a = from
                from = null
                val near = if (a == null || moved) null else edges.minByOrNull { gap(it, at) }?.takeIf { gap(it, at) * scale < 22 * d }
                if (near != null) onTouched(near)
                else if (a != null) onLine(
                    if (upright) Edge(at, at + Vec(0.0, 1.2, 0.0), true)
                    else if (a.floorDistance(at) < 0.15) null else Edge(a, at, false, toward(a, at, t.position))
                ) else if (held >= 0) {
                    if (moved) onEdited()
                } else if (!moved && editing) {
                    t.loop.add(Loop.place(t.loop, at), at)   // новий кут стає між найближчими сусідами
                    onPick(at)
                    onEdited()
                } else if (!moved) performClick()
                held = -1
            }
            MotionEvent.ACTION_CANCEL -> {
                held = -1
                from = null
            }
        }
        invalidate()
        return true
    }

    /** Відстань від точки до лінії на плані. */
    private fun gap(e: Edge, p: Vec): Double {
        val x = e.b.x - e.a.x
        val z = e.b.z - e.a.z
        val k = (((p.x - e.a.x) * x + (p.z - e.a.z) * z) / max(1e-9, x * x + z * z)).coerceIn(0.0, 1.0)
        return Math.hypot(e.a.x + x * k - p.x, e.a.z + z * k - p.z)
    }

    /** Масштаб, у який влізає все відоме. */
    private fun fit(t: RoomTracker) {
        val all = ArrayList<Vec>()
        t.markers.values.forEach { all += it.pos }
        t.points.forEach { all += it.pos }
        all += t.loop
        for (e in t.edges) {
            all += e.a
            all += e.b
        }
        planAt?.let {
            all += it.from
            all += it.to
        } ?: run { all += t.path }
        all += t.position
        val minX = all.minOf { it.x }
        val maxX = all.maxOf { it.x }
        val minZ = all.minOf { it.z }
        val maxZ = all.maxOf { it.z }
        val edge = (if (big) 40 else 14) * d
        scale = min((width - 2 * edge) / max(1.0, maxX - minX), (height - 2 * edge) / max(1.0, maxZ - minZ)).toFloat()
        midX = (minX + maxX) / 2
        midZ = (minZ + maxZ) / 2
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xD0151515.toInt())
        val t = tracker ?: return
        text.textSize = (if (big) 14 else 10) * d
        if (!t.located) {
            canvas.drawText("Покажи мітку", 8 * d, height / 2f, text)
            return
        }
        val me = t.position
        if (!big || !fixed) {
            fit(t)
            fixed = big
        }

        val p0 = planAt
        plan?.let { b ->
            if (p0 != null) {
                frame.set(sx(p0.x0), sy(p0.z0), sx(p0.x0 + p0.w * p0.step), sy(p0.z0 + p0.h * p0.step))
                canvas.drawBitmap(b, null, frame, planPaint)
            }
        }
        line.color = 0xFF5A5A5A.toInt()
        line.strokeWidth = d
        if (big && scale > 110 * d) {                        // зблизька - дрібна сітка по 25 см
            line.color = 0xFF3A3A3A.toInt()
            var q = Math.floor((midX - width / 2.0 / scale) * 4) / 4
            while (sx(q) < width) {
                canvas.drawLine(sx(q), 0f, sx(q), height.toFloat(), line)
                q += 0.25
            }
            q = Math.floor((midZ - height / 2.0 / scale) * 4) / 4
            while (sy(q) < height) {
                canvas.drawLine(0f, sy(q), width.toFloat(), sy(q), line)
                q += 0.25
            }
            line.color = 0xFF5A5A5A.toInt()
        }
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
        for (e in edges) {
            if (!e.drawn && !lines) continue
            val seen = if (e.upright) MAGENTA else WHITE
            if (e.upright) {
                fill.color = seen
                canvas.drawCircle(sx(e.a.x), sy(e.a.z), (if (big) 4f else 2f) * d, fill)
            } else {
                line.color = seen
                line.strokeWidth = (if (e.drawn) (if (big) 3f else 2f) else 1f) * d
                canvas.drawLine(sx(e.a.x), sy(e.a.z), sx(e.b.x), sy(e.b.z), line)
            }
        }
        val a = from
        val b = to
        if (a != null && b != null) {
            line.color = if (upright) MAGENTA else WHITE
            line.strokeWidth = 3 * d
            canvas.drawLine(sx(a.x), sy(a.z), sx(b.x), sy(b.z), line)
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
            if (p == picked) {
                line.color = ORANGE
                line.strokeWidth = 3 * d
                canvas.drawCircle(sx(p.x), sy(p.z), 15 * d, line)
            }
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
        if (!big) return
        canvas.drawText(if (scale > 110 * d) "Клітинка 1 м, дрібна 25 см" else "Клітинка 1 м", 8 * d, height - 8 * d, text)
        for (i in keys.indices) {
            fill.color = 0xE0303840.toInt()
            canvas.drawCircle(keyX(), keyY(i), 20 * d, fill)
            text.textSize = 22 * d
            canvas.drawText(keys[i], keyX() - text.measureText(keys[i]) / 2, keyY(i) + 8 * d, text)
        }
    }
}
