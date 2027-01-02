package com.example.gyroremote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/** Фото кута з трьома лініями: рожева вертикальна і дві білі вздовж підлоги. Чотири точки тягнуться пальцем. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class CornerView(context: Context, private val picture: Bitmap, private val flip: Flip, val marks: DoubleArray, private val fixed: Boolean = false) : View(context) {
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val at = Matrix()
    private var k = 1f
    private var x0 = 0f
    private var y0 = 0f
    private var held = -1
    private var lastX = 0f
    private var lastY = 0f

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        k = minOf(w / picture.width.toFloat(), h / picture.height.toFloat())
        x0 = (w - picture.width * k) / 2
        y0 = (h - picture.height * k) / 2
    }

    private fun spot(i: Int): Pair<Float, Float> {
        val (x, y) = flip.show(marks[i * 2], marks[i * 2 + 1])
        return x.toFloat() * k + x0 to y.toFloat() * k + y0
    }

    private fun lines(c: Canvas, spots: List<Pair<Float, Float>>, width: Float) {
        for (i in 1..3) {
            line.strokeWidth = width * 2
            line.color = 0x99000000.toInt()
            c.drawLine(spots[0].first, spots[0].second, spots[i].first, spots[i].second, line)
            line.strokeWidth = width
            line.color = if (i == 1) PINK else Color.WHITE
            c.drawLine(spots[0].first, spots[0].second, spots[i].first, spots[i].second, line)
        }
    }

    override fun onDraw(c: Canvas) {
        at.setScale(k, k)
        at.postTranslate(x0, y0)
        c.drawBitmap(picture, at, paint)
        val spots = List(4) { spot(it) }
        lines(c, spots, 2 * d)
        if (fixed) return
        for (i in 0..3) {
            dot.color = 0xAA000000.toInt()
            c.drawCircle(spots[i].first, spots[i].second, 11 * d, dot)
            dot.color = if (i == 1) PINK else if (i == 0) YELLOW else Color.WHITE
            c.drawCircle(spots[i].first, spots[i].second, (if (i == held) 4 else 8) * d, dot)
        }
        if (held >= 0) lens(c, spots)
    }

    /** Лупа: палець закриває саме те місце, у яке треба влучити. */
    private fun lens(c: Canvas, spots: List<Pair<Float, Float>>) {
        val r = 74 * d
        val (x, y) = spots[held]
        val cx = if (x < width / 2f && y < r * 3) width - r - 8 * d else r + 8 * d
        val cy = r + 8 * d
        c.save()
        c.clipPath(Path().apply { addCircle(cx, cy, r, Path.Direction.CW) })
        c.drawColor(Color.BLACK)
        val zoom = 4f
        c.translate(cx, cy)
        c.scale(zoom, zoom)
        c.translate(-x, -y)
        c.drawBitmap(picture, at, paint)
        lines(c, spots, 0.6f * d)
        c.restore()
        line.strokeWidth = 2 * d
        line.color = YELLOW
        line.style = Paint.Style.STROKE
        c.drawCircle(cx, cy, r, line)
        line.style = Paint.Style.FILL
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (fixed) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                held = (0..3).minByOrNull { i -> spot(i).let { hypot(it.first - e.x, it.second - e.y) } } ?: 0
                lastX = e.x
                lastY = e.y
            }
            MotionEvent.ACTION_MOVE -> if (held >= 0) {
                // точка рухається повільніше за палець: так легше влучити
                val (x, y) = spot(held)
                val nx = ((x + (e.x - lastX) * SLOW - x0) / k).toDouble().coerceIn(0.0, flip.wide - 1.0)
                val ny = ((y + (e.y - lastY) * SLOW - y0) / k).toDouble().coerceIn(0.0, flip.tall - 1.0)
                val (u, v) = flip.back(nx, ny)
                marks[held * 2] = u
                marks[held * 2 + 1] = v
                lastX = e.x
                lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> held = -1
        }
        invalidate()
        return true
    }

    private companion object {
        const val SLOW = 0.6f
        val PINK = 0xFFFF3DD0.toInt()
        val YELLOW = 0xFFFFD83D.toInt()
    }
}
