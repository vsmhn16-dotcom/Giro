package com.example.gyroremote

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Сирі пікселі кадру камери: скопіювати, оцінити різкість, упізнати зіпсоване фото. */
object Pixels {
    /**
     * Один шар кадру. bytes беремо в кадру один раз: ARCore щоразу дає новий буфер, і місце, виставлене
     * в попередньому, губиться. Через це раніше весь знімок складався з одного рядка.
     */
    class Layer(val bytes: ByteBuffer, val row: Int, val step: Int)

    fun grey(y: Layer, w: Int, h: Int, out: ByteArray = ByteArray(w * h)): ByteArray {
        for (r in 0 until h) {
            y.bytes.position(r * y.row)
            y.bytes.get(out, r * w, w)
        }
        return out
    }

    fun nv21(y: Layer, u: Layer, v: Layer, w: Int, h: Int): ByteArray {
        val out = grey(y, w, h, ByteArray(w * h * 3 / 2))
        var i = w * h
        for (r in 0 until h / 2) for (c in 0 until w / 2) {
            out[i++] = v.bytes.get(r * v.row + c * v.step)
            out[i++] = u.bytes.get(r * u.row + c * u.step)
        }
        return out
    }

    /** Різкість: що більше, то чіткіші дрібні деталі. Змазаний від руху кадр дає мало. */
    fun sharp(g: ByteArray, w: Int, h: Int): Double {
        fun at(x: Int, y: Int) = g[y * w + x].toInt() and 0xFF
        var sum = 0.0
        var n = 0
        for (y in 2 until h - 2 step 3) for (x in 2 until w - 2 step 3) {
            val d = (4 * at(x, y) - at(x - 1, y) - at(x + 1, y) - at(x, y - 1) - at(x, y + 1)).toDouble()
            sum += d * d
            n++
        }
        return sum / max(1, n)
    }

    /** Смугасте фото старих версій: усі рядки (або стовпчики) однакові. */
    fun striped(g: ByteArray, w: Int, h: Int): Boolean {
        if (w < 40 || h < 40) return false
        fun at(x: Int, y: Int) = g[y * w + x].toInt() and 0xFF
        var rows = 0.0
        var columns = 0.0
        for (i in 1..8) {
            for (x in 0 until w) rows += abs(at(x, h * i / 17) - at(x, h * (i + 8) / 17)) / (8.0 * w)
            for (y in 0 until h) columns += abs(at(w * i / 17, y) - at(w * (i + 8) / 17, y)) / (8.0 * h)
        }
        return max(rows, columns) > 6 && min(rows, columns) < max(rows, columns) * 0.15
    }
}
