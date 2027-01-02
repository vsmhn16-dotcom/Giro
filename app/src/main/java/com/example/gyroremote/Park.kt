package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Місце на екрані: 0..1 зліва направо і згори вниз. */
data class Spot(val x: Float, val y: Float)

/**
 * Смужки парктроніка: чотири точки, які людина тягне пальцем.
 * Нижні дві - червона межа (стоп), верхні дві - жовта (повільніше).
 * Бокові лінії між ними показують ширину робота.
 */
class ParkLines(
    var nearLeft: Spot = Spot(0.12f, 0.92f), var nearRight: Spot = Spot(0.88f, 0.92f),
    var farLeft: Spot = Spot(0.30f, 0.66f), var farRight: Spot = Spot(0.70f, 0.66f),
    /** Нахил камери, при якому точки поставили: від нього рахуємо поправку. null - без поправки. */
    var pitch: Double? = null
) {
    val spots get() = listOf(nearLeft, nearRight, farLeft, farRight)

    /** lowest - нижче кнопки, там точку вже не схопиш. */
    fun move(index: Int, to: Spot, symmetric: Boolean, lowest: Float = 1f) {
        val p = Spot(to.x.coerceIn(0f, 1f), to.y.coerceIn(0f, lowest))
        fun mirror(q: Spot) = Spot(1 - q.x, q.y)
        when (index) {
            0 -> { nearLeft = p; if (symmetric) nearRight = mirror(p) }
            1 -> { nearRight = p; if (symmetric) nearLeft = mirror(p) }
            2 -> { farLeft = p; if (symmetric) farRight = mirror(p) }
            3 -> { farRight = p; if (symmetric) farLeft = mirror(p) }
        }
    }

    companion object {
        /** Звідки починати, коли точок ще не ставили. */
        fun typical(lowest: Float): ParkLines {
            val near = lowest - 0.03f
            val far = near * 0.7f
            return ParkLines(Spot(0.12f, near), Spot(0.88f, near), Spot(0.30f, far), Spot(0.70f, far))
        }

        /**
         * Робот хитнувся, а підлога лишилась на місці: зсуваємо точку туди, де вона тепер на відео.
         * up - на скільки радіан камера піднялась; tx, ty - тангенси половини кута огляду.
         */
        fun tilted(s: Spot, up: Double, tx: Double, ty: Double): Spot {
            val x = (s.x * 2 - 1) * tx
            val y = (1 - s.y * 2) * ty
            val z = y * sin(up) + cos(up)
            if (z < 0.05) return s
            val y2 = (y * cos(up) - sin(up)) / z
            return Spot(((x / z / tx + 1) / 2).toFloat(), ((1 - y2 / ty) / 2).toFloat())
        }
    }
}

/** Що парктронік дозволяє при такій відстані до перешкоди. */
class ParkRule {
    var redM = 0.40
    var yellowM = 1.00
    private var red = false

    /** 1 - їдь, 0,5 - повільніше, 0 - вперед не можна. */
    fun clearance(distance: Double?): Double {
        // відпускаємо трохи далі, ніж зупинили, щоб не смикатись на самій межі
        red = distance != null && distance < if (red) redM + 0.12 else redM
        return when {
            red -> 0.0
            distance != null && distance < yellowM -> 0.5
            else -> 1.0
        }
    }
}

/**
 * Шукає перешкоду попереду за картою глибини ARCore. Точки переводимо в метри відносно
 * робота і лишаємо тільки ті, що в смузі завширшки з робота і вище підлоги.
 *
 * Це підказка, а не захист: голу стіну, скло й темряву камера може не побачити.
 */
class Obstacles {
    /** Половина ширини смуги, метри. */
    var halfWidth = 0.33
    private val last = ArrayDeque<Double>()

    companion object {
        const val LOW = 0.12                     // нижче - килим і похибка підлоги
        const val HIGH = 1.1
        const val NEAR = 0.15
        const val FAR = 3.0
        private const val STEP = 0.05
        private const val NONE = 99.0
    }

    fun reset() = last.clear()

    /**
     * depth - міліметри, confidence - 0..255; fx, fy, cx, cy - камера в пікселях карти глибини.
     * forward - напрямок робота, floorY - висота підлоги, усе в координатах ARCore.
     */
    fun look(
        w: Int, h: Int, depth: ShortArray, confidence: ByteArray?, fx: Double, fy: Double, cx: Double, cy: Double,
        pose: CameraPose, forward: Vec, floorY: Double
    ): Double? {
        val eye = pose.point(Vec(0.0, 0.0, 0.0))
        val f = Vec(forward.x, 0.0, forward.z).let { it * (1 / max(1e-6, it.length)) }
        // напрямки осей знімка у світі: так дешевше, ніж множити матрицю на кожну точку
        val ax = pose.direction(Vec(1.0, 0.0, 0.0))
        val ay = pose.direction(Vec(0.0, 1.0, 0.0))
        val az = pose.direction(Vec(0.0, 0.0, 1.0))
        val bins = IntArray(((FAR - NEAR) / STEP).toInt() + 1)
        for (v in 0 until h) for (u in 0 until w) {
            val i = v * w + u
            val mm = depth[i].toInt() and 0xFFFF
            if (mm == 0 || mm > 5000) continue
            if (confidence != null && (confidence[i].toInt() and 0xFF) < 128) continue
            val z = mm / 1000.0
            val p = ax * ((u - cx) / fx * z) + ay * ((v - cy) / fy * z) + az * z
            val above = eye.y + p.y - floorY
            if (above < LOW || above > HIGH) continue
            val ahead = p.x * f.x + p.z * f.z
            if (ahead < NEAR || ahead >= FAR) continue
            val side = p.x * f.z - p.z * f.x
            if (abs(side) > halfWidth) continue
            bins[((ahead - NEAR) / STEP).toInt()]++
        }
        var found = NONE
        for (i in bins.indices) {
            val d = NEAR + i * STEP
            // стільки точок дає предмет 10 на 10 см на такій відстані; вимагаємо третину
            val need = max(6.0, 0.01 * fx * fy / (d * d) * 0.33)
            if (bins[i] + bins.getOrElse(i + 1) { 0 } + bins.getOrElse(i + 2) { 0 } >= need) {
                found = d + STEP * 1.5                  // середина трьох клітинок
                break
            }
        }
        // один хибний знімок нічого не міняє: беремо середній з трьох
        last.addLast(found)
        while (last.size > 3) last.removeFirst()
        if (last.size < 3) return null
        val mid = last.sorted()[1]
        return if (mid >= NONE) null else mid
    }
}
