package com.example.gyroremote

import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import org.opencv.objdetect.ArucoDetector
import org.opencv.objdetect.DetectorParameters
import org.opencv.objdetect.Objdetect
import kotlin.math.abs

/** Положення камери в ARCore: матриця 4x4, стовпцями, як її дає Pose.toMatrix. */
class CameraPose(private val m: FloatArray) {
    /** Напрямок із координат знімка (X праворуч, Y вниз, Z уперед) у світ ARCore. */
    fun direction(v: Vec): Vec {
        val x = v.x
        val y = -v.y
        val z = -v.z
        return Vec(
            m[0] * x + m[4] * y + m[8] * z,
            m[1] * x + m[5] * y + m[9] * z,
            m[2] * x + m[6] * y + m[10] * z
        )
    }

    fun point(v: Vec) = direction(v) + Vec(m[12].toDouble(), m[13].toDouble(), m[14].toDouble())

    /** Де верх світу в координатах знімка. */
    val up get() = Vec(m[1].toDouble(), -m[5].toDouble(), -m[9].toDouble())
}

/**
 * pos - центр мітки, normal - куди вона дивиться, top - куди її верхній край; усе в координатах знімка.
 * sure - поворот виміряно однозначно: здалеку мітка, повернута трохи ліворуч і трохи праворуч, однакова.
 */
class FoundMarker(
    val id: Int, val pos: Vec, val normal: Vec, val top: Vec, val error: Double, val sure: Boolean,
    /** Друге можливе положення: дзеркальне. null - обидва майже однакові. */
    val twin: FoundMarker? = null
)

/** Шукає мітки ArUco 4x4_50 на сірому знімку. */
class MarkerFinder {
    private val detector = ArucoDetector(
        Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50),
        DetectorParameters().apply { set_cornerRefinementMethod(Objdetect.CORNER_REFINE_SUBPIX) }
    )

    fun find(gray: Mat, fx: Double, fy: Double, cx: Double, cy: Double, side: Double, up: Vec): List<FoundMarker> {
        val corners = ArrayList<Mat>()
        val ids = Mat()
        detector.detectMarkers(gray, corners, ids)
        if (corners.isEmpty()) return emptyList()

        val k = Mat.eye(3, 3, CvType.CV_64F)
        k.put(0, 0, fx)
        k.put(1, 1, fy)
        k.put(0, 2, cx)
        k.put(1, 2, cy)
        val h = side / 2
        val shape = MatOfPoint3f(Point3(-h, h, 0.0), Point3(h, h, 0.0), Point3(h, -h, 0.0), Point3(-h, -h, 0.0))

        val result = ArrayList<FoundMarker>()
        for (i in corners.indices) {
            val c = corners[i]
            val image = MatOfPoint2f(*Array(4) { j -> c.get(0, j).let { Point(it[0], it[1]) } })
            solve(ids.get(i, 0)[0].toInt(), shape, image, k, up)?.let { result += it }
        }
        return result
    }

    // Квадрат на знімку має два можливі положення. Правильне обираємо за точністю і за тим,
    // що мітки висять рівно на стіні або лежать на підлозі.
    private fun solve(id: Int, shape: MatOfPoint3f, image: MatOfPoint2f, k: Mat, up: Vec): FoundMarker? {
        val rs = ArrayList<Mat>()
        val ts = ArrayList<Mat>()
        val errors = Mat()
        Calib3d.solvePnPGeneric(
            shape, image, k, MatOfDouble(), rs, ts, false,
            Calib3d.SOLVEPNP_IPPE_SQUARE, Mat(), Mat(), errors
        )
        val options = ArrayList<Pair<Double, FoundMarker>>()
        for (i in rs.indices) {
            val rm = Mat()
            Calib3d.Rodrigues(rs[i], rm)
            val r = DoubleArray(9)
            rm.get(0, 0, r)
            val t = DoubleArray(3) { ts[i].get(it, 0)[0] }
            if (t[2] <= 0) continue
            val error = errors.get(i, 0)[0]
            val normal = Vec(r[2], r[5], r[8])
            val upward = normal.dot(up)
            val tilt = minOf(abs(upward), abs(1 - upward))
            options += error + 2 * tilt to
                FoundMarker(id, Vec(t[0], t[1], t[2]), normal, Vec(r[1], r[4], r[7]), error, true)
        }
        options.sortBy { it.first }
        val best = options.firstOrNull() ?: return null
        val other = options.getOrNull(1) ?: return best.second
        val same = best.second.normal.dot(other.second.normal) > 0.99      // менше 8 градусів - байдуже
        val sure = same || other.first > best.first * 1.5 + 0.05
        return best.second.let { FoundMarker(id, it.pos, it.normal, it.top, it.error, sure, if (same) null else other.second) }
    }

    companion object {
        /** Переводить знайдену мітку в координати ARCore. */
        fun toSight(f: FoundMarker, pose: CameraPose, ms: Long): MarkerSight {
            val normal = pose.direction(f.normal)
            val floor = normal.y > 0.7
            val dir = if (floor) pose.direction(f.top) else normal
            val twin = f.twin?.let { pose.direction(if (floor) it.top else it.normal).azimuth }
            return MarkerSight(
                f.id, pose.point(f.pos), dir.azimuth, floor, f.pos.length, ms, f.sure, normal,
                pose.point(Vec(0.0, 0.0, 0.0)), twin, if (f.twin == null) 1.0 else ((f.twin.error + 0.1) / (f.error + 0.1)).coerceIn(0.5, 4.0)
            )
        }
    }
}
