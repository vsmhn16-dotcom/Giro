package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random

class PixelsTest {
    private val w = 64
    private val h = 48

    /** Кадр із запасом у кінці рядка і кольорами через один, як у справжньої камери. */
    @Test
    fun copiesEveryRow() {
        val row = w + 16
        val y = ByteBuffer.allocateDirect(row * h)
        for (r in 0 until h) for (c in 0 until w) y.put(r * row + c, (r * 3 + c).toByte())
        val uv = ByteBuffer.allocateDirect(row * h / 2)
        for (r in 0 until h / 2) for (c in 0 until w / 2) {
            uv.put(r * row + c * 2, (r + 100).toByte())
            uv.put(r * row + c * 2 + 1, (c + 50).toByte())
        }
        val v = uv.duplicate().apply { position(1) }.slice()
        val out = Pixels.nv21(Pixels.Layer(y.asReadOnlyBuffer(), row, 1), Pixels.Layer(uv, row, 2), Pixels.Layer(v, row, 2), w, h)
        for (r in 0 until h) for (c in 0 until w) assertEquals((r * 3 + c).toByte(), out[r * w + c])
        for (r in 0 until h / 2) for (c in 0 until w / 2) {
            assertEquals((c + 50).toByte(), out[w * h + r * w + c * 2])
            assertEquals((r + 100).toByte(), out[w * h + r * w + c * 2 + 1])
        }
    }

    @Test
    fun knowsBadPhotos() {
        val rnd = Random(2)
        val line = ByteArray(w) { rnd.nextInt(256).toByte() }
        val rows = ByteArray(w * h) { (line[it % w] + rnd.nextInt(3)).toByte() }
        for (i in rows.indices) rows[i] = (((line[i % w].toInt() and 0xFF) * 0.9).toInt() + rnd.nextInt(3)).toByte()
        assertTrue(Pixels.striped(rows, w, h))
        val turned = ByteArray(w * h) { rows[(it % h) * w + it / h] }
        assertTrue(Pixels.striped(turned, h, w))
        val real = ByteArray(w * h) { ((it % w / 9 * 40 + it / w / 7 * 50) % 256).toByte() }
        assertTrue(!Pixels.striped(real, w, h))
        assertTrue(!Pixels.striped(ByteArray(w * h) { 120 }, w, h))
        // змазане фото менш чітке
        val soft = ByteArray(w * h) { i -> if (i % w in 3 until w - 3) ((-3..3).sumOf { real[i + it].toInt() and 0xFF } / 7).toByte() else real[i] }
        assertTrue(Pixels.sharp(soft, w, h) < Pixels.sharp(real, w, h) * 0.8)
    }
}
