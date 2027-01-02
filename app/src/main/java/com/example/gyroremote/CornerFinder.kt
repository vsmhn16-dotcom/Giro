package com.example.gyroremote

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import java.util.Random
import kotlin.math.abs
import kotlin.math.max

/**
 * Впізнає кути кімнати за їхніми фото: знаходить у кадрі ті самі дрібні деталі, що на фото, і за тим,
 * де кожна з них на карті, рахує місце камери. Лише в одному робочому потоці.
 */
class CornerFinder {
    private class Known(val corner: CornerPhoto, val about: Mat, val places: List<Vec>)

    /** place - world -> карта; eye - де камера на карті. */
    class Seen(val corner: CornerPhoto, val fix: PhotoFix.Found, val place: RoomMatch.Place)

    // поріг нижчий за звичний: на світлих стінах і дверях деталі бліді
    private val sift by lazy { SIFT.create(1500, 3, 0.02, 10.0, 1.6) }
    private val all = ArrayList<Known>()
    private val rnd = Random(1)

    /** Скільки фото готові до звірки. */
    @Volatile var ready = 0
        private set

    fun clear() {
        all.forEach { it.about.release() }
        all.clear()
        ready = 0
    }

    private class Details(val u: DoubleArray, val v: DoubleArray, val about: Mat)

    private fun details(grey: Mat): Details {
        val k = SIDE / max(grey.cols(), grey.rows())
        val small = if (k < 1) Mat().also { Imgproc.resize(grey, it, Size(), k, k, Imgproc.INTER_AREA) } else grey
        val points = MatOfKeyPoint()
        val about = Mat()
        sift.detectAndCompute(small, Mat(), points, about)
        val s = if (k < 1) k else 1.0
        val list = points.toArray()
        if (small !== grey) small.release()
        return Details(DoubleArray(list.size) { list[it].pt.x / s }, DoubleArray(list.size) { list[it].pt.y / s }, about)
    }

    /** Готує фото до звірки. false - на ньому замало деталей: гола стіна, темно або змазано. */
    fun add(c: CornerPhoto, grey: Mat): Boolean {
        val d = details(grey)
        val good = d.u.indices.mapNotNull { i -> c.place(d.u[i], d.v[i])?.let { i to it } }
        if (good.size < 60) return false
        val about = Mat(good.size, d.about.cols(), d.about.type())
        good.forEachIndexed { row, (i, _) -> d.about.row(i).copyTo(about.row(row)) }
        d.about.release()
        all.removeAll { it.corner.name == c.name }
        all += Known(c, about, good.map { it.second })
        ready = all.size
        return true
    }

    fun remove(name: String) {
        all.removeAll { it.corner.name == name }
        ready = all.size
    }

    /** Карту розтягнули: ті самі фото, але деталі на них тепер на нових місцях. */
    fun renew(news: List<CornerPhoto>, grow: Double) {
        for (i in all.indices) {
            val old = all[i]
            val c = news.firstOrNull { it.name == old.corner.name } ?: continue
            all[i] = Known(c, old.about, old.places.map { c.corner + (it - old.corner.corner) * grow })
        }
    }

    /**
     * map - як світ лежить на карті зараз (масштаб потрібен завжди); sure - цьому місцю можна вірити: тоді,
     * щоб упізнати кут там, де він і має бути, досить менше деталей.
     * grey - кадр камери, seat - де вона у світі ARCore, high - висота камери над підлогою (NaN - невідома).
     * want - які кути варто перевіряти.
     */
    fun find(grey: Mat, g: Glass, seat: Seat, high: Double, map: MapFrame, sure: Boolean, want: (CornerPhoto) -> Boolean): Seen? {
        val list = all.filter { want(it.corner) }
        if (list.isEmpty()) return null
        val d = details(grey)
        if (d.about.rows() < 30) return null
        var best: Seen? = null
        for (k in list) {
            val pairs = ArrayList<MatOfDMatch>()
            BFMatcher.create(Core.NORM_L2).knnMatch(d.about, k.about, pairs, 2)
            val rays = ArrayList<Vec>()
            val points = ArrayList<Vec>()
            for (p in pairs) {
                val m = p.toArray()
                p.release()
                if (m.size < 2 || m[0].distance > 0.78f * m[1].distance) continue
                val i = m[0].queryIdx
                rays += seat.ray((d.u[i] - g.cx) / g.fx, (d.v[i] - g.cy) / g.fy)
                points += k.places[m[0].trainIdx]
            }
            val f = PhotoFix.solve(rays, points, rnd) ?: continue
            val expected = sure && abs(wrapAngle(f.turn - map.yaw)) < 0.12 && map.toMap(seat.eye).floorDistance(f.eye) < 0.4
            if (f.hits < (if (expected) 11 else HITS) || f.hits < rays.size * (if (expected) 0.08 else 0.15) || f.error > 0.05) continue
            // висоту камери знаємо й без фото: чи вона та сама
            if (!high.isNaN() && Math.abs(f.eye.y - k.corner.corner.y - high) > 0.15) continue
            if (f.hits > (best?.fix?.hits ?: 0)) {
                val e = (seat.eye * map.scale).turned(f.turn)
                best = Seen(k.corner, f, RoomMatch.Place(f.turn, f.eye.x - e.x, f.eye.z - e.z, 1.0))
            }
        }
        d.about.release()
        return best
    }

    private companion object {
        const val SIDE = 960.0
        const val HITS = 18
    }
}
