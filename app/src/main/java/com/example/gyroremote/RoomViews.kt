package com.example.gyroremote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.opengl.Matrix
import android.view.View
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

private const val WHITE = 0xFFFFFFFF.toInt()
private const val SHADE = 0xB0000000.toInt()
private const val GREEN = 0xFF2ECC71.toInt()
private const val BLUE = 0xFF4DA3FF.toInt()
private const val ORANGE = 0xFFFF9F43.toInt()
private const val GREY = 0xFF9AA0A6.toInt()

/** Підписи міток, точки і стрілка поверх відео. */
class RoomOverlay(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * d
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 15 * d
        color = WHITE
    }
    private val path = Path()

    private var tracker: RoomTracker? = null
    private var target: MapPoint? = null
    private val sights = HashMap<Int, MarkerSight>()
    private val viewProjection = FloatArray(16)
    private var ready = false

    fun show(tracker: RoomTracker, target: MapPoint?, seen: Collection<MarkerSight>, matrix: FloatArray?) {
        this.tracker = tracker
        this.target = target
        sights.clear()
        seen.forEach { sights[it.id] = it }
        ready = matrix != null
        if (matrix != null) matrix.copyInto(viewProjection)
        invalidate()
    }

    /** Точка світу ARCore на екрані; null - вона позаду. */
    private fun project(world: Vec): Pair<Float, Float>? {
        val out = FloatArray(4)
        Matrix.multiplyMV(
            out, 0, viewProjection, 0,
            floatArrayOf(world.x.toFloat(), world.y.toFloat(), world.z.toFloat(), 1f), 0
        )
        if (out[3] < 0.05f) return null
        return (out[0] / out[3] + 1) / 2 * width to (1 - out[1] / out[3]) / 2 * height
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
        val t = tracker ?: return
        if (!ready) return
        for (s in sights.values) {
            val (x, y) = project(s.pos) ?: continue
            stroke.color = GREEN
            canvas.drawCircle(x, y, 10 * d, stroke)
            val name = t.markers[s.id]?.name ?: "нова ${s.id}"
            tag(canvas, String.format(Locale.US, "%s  %.1f м", name, s.distance), x, y + 16 * d, GREEN)
        }
        if (!t.located) return
        for (p in t.points) {
            val (x, y) = project(t.toWorld(p.pos)) ?: continue
            fill.color = if (p === target) ORANGE else BLUE
            canvas.drawCircle(x, y, 8 * d, fill)
            tag(canvas, String.format(Locale.US, "%s  %.1f м", p.name, t.position.floorDistance(p.pos)), x, y + 12 * d, fill.color)
        }
        target?.let { drawArrow(canvas, t.guideTo(it.pos)) }
    }

    private fun drawArrow(c: Canvas, g: RoomTracker.Guide) {
        val x = width / 2f
        val y = height * 0.62f
        val r = 46 * d
        fill.color = SHADE
        c.drawCircle(x, y, r * 1.35f, fill)
        if (g.distance < 0.3) {
            stroke.color = GREEN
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

/** Карта кімнати, вигляд зверху. Клітинка - 1 метр. */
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

    fun show(tracker: RoomTracker, target: MapPoint?) {
        this.tracker = tracker
        this.target = target
        invalidate()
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
        val all = t.markers.values.map { it.pos } + t.points.map { it.pos } + t.path + me
        val minX = all.minOf { it.x }
        val maxX = all.maxOf { it.x }
        val minZ = all.minOf { it.z }
        val maxZ = all.maxOf { it.z }
        val edge = 22 * d
        val scale = min(
            (width - 2 * edge) / max(2.0, maxX - minX),
            (height - 2 * edge) / max(2.0, maxZ - minZ)
        ).toFloat()
        val midX = (minX + maxX) / 2
        val midZ = (minZ + maxZ) / 2
        fun sx(x: Double) = width / 2f + ((x - midX) * scale).toFloat()
        fun sy(z: Double) = height / 2f + ((z - midZ) * scale).toFloat()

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
        if (big) canvas.drawText("Клітинка 1 м", 8 * d, height - 8 * d, text)
    }
}
