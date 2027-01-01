package com.example.gyroremote

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Три графіки один під одним:
 *  1) швидкість під час останнього гальмування;
 *  2) справжній нахил і кут, який підмішує плата, за той самий час;
 *  3) вивчений графік: який кут підмішувати на якій швидкості.
 * Дотик до перших двох показує точні числа.
 */
class BrakeGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private class Sample(val ms: Long, val speed: Float, val lean: Float, val mixed: Float, val state: Int)

    private companion object {
        const val STATE_BRAKE = 2
        const val BEFORE_MS = 700L      // скільки показати до гальма
        const val AFTER_MS = 1300L      // і скільки після
        const val SPEED_COLOR = 0xFF3987E5.toInt()
        const val MIXED_COLOR = 0xFFD95926.toInt()
        const val LEAN_COLOR = 0xFF199E70.toInt()
        const val GRID_COLOR = 0xFF333333.toInt()
        const val ZERO_COLOR = 0xFF666666.toInt()
        const val INK = 0xFFEEEEEE.toInt()
        const val INK_SOFT = 0xFFAAAAAA.toInt()
    }

    private val density = resources.displayMetrics.density
    private val recent = ArrayDeque<Sample>()    // останні секунди їзди
    private var brake = listOf<Sample>()         // записане гальмування
    private var brakeStart = 0L
    private var brakeEnd = 0L                    // 0 - ще триває
    private var recording = false

    private var curve = listOf<Float>()
    private var oldCurve = listOf<Float>()       // графік до останньої зміни
    private var touchX = -1f

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = density }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * density }
    private val dash = DashPathEffect(floatArrayOf(5 * density, 4 * density), 0f)
    private val path = Path()

    fun addSample(ms: Long, speed: Float, lean: Float, mixed: Float, state: Int) {
        val last = recent.lastOrNull()
        if (last != null && ms - last.ms > 1500) recent.clear()      // зв'язок пропадав
        val s = Sample(ms, speed, lean, mixed, state)
        if (state == STATE_BRAKE && last?.state != STATE_BRAKE) {
            recording = true
            brakeStart = ms
            brakeEnd = 0
            brake = recent.filter { ms - it.ms <= BEFORE_MS }
        }
        recent.addLast(s)
        while (recent.size > 100) recent.removeFirst()
        if (!recording) return
        brake = brake + s
        if (state != STATE_BRAKE && brakeEnd == 0L) brakeEnd = ms
        if (brakeEnd != 0L && ms - brakeEnd > AFTER_MS || ms - brakeStart > 12_000) recording = false
        invalidate()
    }

    fun setCurve(values: List<Float>) {
        if (values == curve) return
        oldCurve = curve
        curve = values
        invalidate()
    }

    fun clear() {
        recent.clear()
        brake = listOf()
        recording = false
        oldCurve = listOf()
        curve = listOf()
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // екран і далі можна гортати: рух угору-вниз забере собі ScrollView
        touchX = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> event.x
            else -> touchX
        }
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val left = 34 * density
        val right = width - 8 * density
        val title = 46 * density
        val axis = 18 * density
        val third = height / 3f

        drawBrake(canvas, left, right, title, third - axis, third + title, 2 * third - axis)
        drawCurve(canvas, left, right, 2 * third + title, height - axis - 2 * density)
    }

    private fun drawBrake(c: Canvas, left: Float, right: Float, top1: Float, bottom1: Float, top2: Float, bottom2: Float) {
        label(c, "Останнє гальмування: швидкість, км/год", 0f, top1 - 30 * density, INK)
        val y2 = top2 - 30 * density
        label(c, "Кути, °", 0f, y2, INK)
        var x = text.measureText("Кути, °") + 14 * density
        x = legend(c, x, y2, MIXED_COLOR, "підмішаний")
        legend(c, x, y2, LEAN_COLOR, "справжній нахил")

        // їхали назад - перевертаємо, щоб рух завжди був угору
        val sign = if ((brake.firstOrNull { it.ms >= brakeStart }?.speed ?: 1f) < 0) -1f else 1f
        val from = brake.firstOrNull()?.ms ?: 0L
        val span = max(2000L, (brake.lastOrNull()?.ms ?: 0L) - from).toFloat()
        val px = { ms: Long -> left + (right - left) * (ms - from) / span }

        val topSpeed = ceil(max(6f, brake.maxOfOrNull { it.speed * sign } ?: 0f) / 2) * 2
        val lowSpeed = if ((brake.minOfOrNull { it.speed * sign } ?: 0f) < -0.5f) -2f else 0f
        val py1 = scale(top1, bottom1, lowSpeed, topSpeed)
        grid(c, left, right, lowSpeed, topSpeed, 2f, py1)

        val big = brake.maxOfOrNull { max(abs(it.lean), abs(it.mixed)) } ?: 0f
        val topAngle = ceil(max(10f, big) / 5) * 5
        val py2 = scale(top2, bottom2, -topAngle, topAngle)
        grid(c, left, right, -topAngle, topAngle, if (topAngle > 15) 10f else 5f, py2)

        if (brake.isEmpty()) {
            label(c, "Ще не було гальмувань", left + 12 * density, (top1 + bottom1) / 2, INK_SOFT)
            label(c, "Розженись прямо і відпусти стік", left + 12 * density, (top2 + bottom2) / 2 - 8 * density, INK_SOFT)
            return
        }

        // межі гальмування
        thin.color = ZERO_COLOR
        for (ms in listOf(brakeStart, brakeEnd)) {
            if (ms == 0L) continue
            c.drawLine(px(ms), top1, px(ms), bottom1, thin)
            c.drawLine(px(ms), top2, px(ms), bottom2, thin)
        }
        var s = 0
        while (s * 1000 <= span) {
            val sx = left + (right - left) * s * 1000 / span
            centered(c, "$s с", sx, bottom2 + 14 * density)
            centered(c, "$s с", sx, bottom1 + 14 * density)
            s++
        }

        plot(c, brake.map { px(it.ms) to py1(it.speed * sign) }, SPEED_COLOR, false)
        plot(c, brake.map { px(it.ms) to py2(it.lean * sign) }, LEAN_COLOR, false)
        plot(c, brake.map { px(it.ms) to py2(it.mixed * sign) }, MIXED_COLOR, false)

        if (touchX < left) return
        val near = brake.minByOrNull { abs(px(it.ms) - touchX) } ?: return
        val nx = px(near.ms)
        thin.color = INK_SOFT
        c.drawLine(nx, top1, nx, bottom1, thin)
        c.drawLine(nx, top2, nx, bottom2, thin)
        bubble(c, String.format(Locale.US, "%.1f км/год", near.speed * sign), nx, top1, right)
        bubble(
            c, String.format(Locale.US, "підмішано %.1f°, нахил %.1f°", near.mixed * sign, near.lean * sign),
            nx, top2, right
        )
    }

    private fun drawCurve(c: Canvas, left: Float, right: Float, top: Float, bottom: Float) {
        label(c, "Вивчений графік: кут гальма, °", 0f, top - 14 * density, INK)
        val peak = max(curve.maxOrNull() ?: 0f, oldCurve.maxOrNull() ?: 0f)
        val high = ceil(max(10f, peak) / 5) * 5
        val py = scale(top, bottom, 0f, high)
        grid(c, left, right, 0f, high, 5f, py)
        val px = { kmh: Float -> left + (right - left) * kmh / 7f }
        for (k in 1..6) centered(c, if (k == 6) "6 км/год" else "$k", px(k.toFloat()), bottom + 14 * density)
        if (oldCurve.size == 7) plot(c, oldCurve.mapIndexed { i, v -> px(i + 0.5f) to py(v) }, INK_SOFT, true)
        if (curve.size != 7) return
        val points = curve.mapIndexed { i, v -> px(i + 0.5f) to py(v) }
        plot(c, points, MIXED_COLOR, false)
        dot.color = MIXED_COLOR
        for ((x, y) in points) c.drawCircle(x, y, 4 * density, dot)
        if (oldCurve.size == 7) {
            val w = text.measureText("пунктир - до останньої зміни")
            label(c, "пунктир - до останньої зміни", right - w, bottom - 8 * density, INK_SOFT)
        }
    }

    private fun scale(top: Float, bottom: Float, low: Float, high: Float): (Float) -> Float =
        { v -> bottom - (bottom - top) * (v - low) / (high - low) }

    private fun grid(c: Canvas, left: Float, right: Float, low: Float, high: Float, step: Float, y: (Float) -> Float) {
        var v = low
        while (v <= high + 0.01f) {
            thin.color = if (v == 0f) ZERO_COLOR else GRID_COLOR
            c.drawLine(left, y(v), right, y(v), thin)
            val t = v.toInt().toString()
            label(c, t, left - 6 * density - text.measureText(t), y(v) + 4 * density, INK_SOFT)
            v += step
        }
    }

    private fun plot(c: Canvas, points: List<Pair<Float, Float>>, color: Int, dashed: Boolean) {
        path.reset()
        points.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        line.color = color
        line.pathEffect = if (dashed) dash else null
        c.drawPath(path, line)
    }

    private fun label(c: Canvas, s: String, x: Float, y: Float, color: Int) {
        text.color = color
        c.drawText(s, x, y, text)
    }

    private fun centered(c: Canvas, s: String, x: Float, y: Float) {
        val w = text.measureText(s)
        label(c, s, (x - w / 2).coerceIn(0f, width - w), y, INK_SOFT)
    }

    private fun legend(c: Canvas, x: Float, y: Float, color: Int, s: String): Float {
        line.color = color
        line.pathEffect = null
        c.drawLine(x, y - 4 * density, x + 14 * density, y - 4 * density, line)
        label(c, s, x + 19 * density, y, INK)
        return x + 19 * density + text.measureText(s) + 12 * density
    }

    private fun bubble(c: Canvas, s: String, x: Float, top: Float, right: Float) {
        val w = text.measureText(s) + 12 * density
        val bx = if (x + w + 6 * density > right) x - w - 6 * density else x + 6 * density
        dot.color = 0xFF2A2A2A.toInt()
        c.drawRoundRect(bx, top - 23 * density, bx + w, top - 3 * density, 4 * density, 4 * density, dot)
        label(c, s, bx + 6 * density, top - 9 * density, INK)
    }
}
