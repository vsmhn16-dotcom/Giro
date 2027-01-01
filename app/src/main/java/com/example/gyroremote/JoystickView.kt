package com.example.gyroremote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Простий вертикальний джойстик: тягнеш пальцем вгору/вниз, при відпусканні
 * повертається в центр. Значення в діапазоні [-2000, 2000], як кут гіроскопа.
 */
class JoystickView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onValueChanged: ((Int) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#222222")
        style = Paint.Style.FILL
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33AA77")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#555555")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private var knobOffsetY = 0f   // -1f..1f, відносно центру треку
    private var currentValue = 0
    private var active = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val trackMargin = w * 0.25f
        val cornerRadius = w * 0.3f

        canvas.drawRoundRect(trackMargin, 0f, w - trackMargin, h, cornerRadius, cornerRadius, trackPaint)
        canvas.drawRoundRect(trackMargin, 0f, w - trackMargin, h, cornerRadius, cornerRadius, borderPaint)

        val knobRadius = w * 0.42f
        val usableHalfHeight = h / 2f - knobRadius
        val cy = h / 2f - knobOffsetY * usableHalfHeight
        canvas.drawCircle(w / 2f, cy, knobRadius, knobPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                // Стік лежить у списку, що прокручується. Без цього список забирає
                // вертикальний рух пальця собі, і стік одразу повертається в центр.
                parent?.requestDisallowInterceptTouchEvent(true)
                active = true
                val h = height.toFloat()
                val knobRadius = width.toFloat() * 0.42f
                val usableHalfHeight = h / 2f - knobRadius
                var rel = (h / 2f - event.y) / usableHalfHeight
                if (rel > 1f) rel = 1f
                if (rel < -1f) rel = -1f
                knobOffsetY = rel
                currentValue = (rel * 2000).toInt()
                onValueChanged?.invoke(currentValue)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                active = false
                knobOffsetY = 0f
                currentValue = 0
                onValueChanged?.invoke(0)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun currentValue(): Int = currentValue

    /** Повертає стік у центр, нічого не надсилаючи. */
    fun reset() {
        active = false
        knobOffsetY = 0f
        currentValue = 0
        invalidate()
    }
}
