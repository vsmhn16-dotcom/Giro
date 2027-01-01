package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.Objdetect
import kotlin.math.PI

/** Малюємо мітку так, як її побачила б камера, і перевіряємо, чи програма знаходить її місце. */
class MarkerFinderTest {
    private val f = 950.0
    private val w = 1280
    private val h = 720
    private val side = 0.15
    private var sureCount = 0

    private fun cross(a: Vec, b: Vec) = Vec(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)
    private fun unit(a: Vec) = a * (1 / a.length)

    /** roll - поворот телефона, градуси: 0 - знімок стоїть рівно, 90 - телефон вертикально. */
    private fun check(center: Vec, normal: Vec, top: Vec, eye: Vec, look: Vec, roll: Double, floor: Boolean, maxCm: Double) {
        // осі камери ARCore: X праворуч, Y угору, Z назад
        val back = unit(eye - look)
        val r0 = unit(cross(Vec(0.0, 1.0, 0.0), back))
        val u0 = cross(back, r0)
        val a = Math.toRadians(roll)
        val right = r0 * Math.cos(a) + u0 * Math.sin(a)
        val up = u0 * Math.cos(a) - r0 * Math.sin(a)
        val pose = CameraPose(
            floatArrayOf(
                right.x.toFloat(), right.y.toFloat(), right.z.toFloat(), 0f,
                up.x.toFloat(), up.y.toFloat(), up.z.toFloat(), 0f,
                back.x.toFloat(), back.y.toFloat(), back.z.toFloat(), 0f,
                eye.x.toFloat(), eye.y.toFloat(), eye.z.toFloat(), 1f
            )
        )

        val marker = Mat()
        Objdetect.generateImageMarker(Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50), 7, 300, marker, 1)
        val sheet = Mat(420, 420, CvType.CV_8U, Scalar(235.0))
        marker.copyTo(Mat(sheet, Rect(60, 60, 300, 300)))
        val mr = cross(top, normal)
        val s = side / 2 * 1.4
        val world = listOf(mr * -s + top * s, mr * s + top * s, mr * s - top * s, mr * -s - top * s).map { it + center }
        val px = world.map {
            val v = it - eye
            val z = -v.dot(back)
            Point(f * v.dot(right) / z + w / 2, -f * v.dot(up) / z + h / 2)
        }
        val image = Mat(h, w, CvType.CV_8U, Scalar(120.0))
        val m = Imgproc.getPerspectiveTransform(
            MatOfPoint2f(Point(0.0, 0.0), Point(419.0, 0.0), Point(419.0, 419.0), Point(0.0, 419.0)),
            MatOfPoint2f(*px.toTypedArray())
        )
        Imgproc.warpPerspective(sheet, image, m, Size(w.toDouble(), h.toDouble()), Imgproc.INTER_AREA, Core.BORDER_TRANSPARENT)
        Imgproc.GaussianBlur(image, image, Size(3.0, 3.0), 0.8)
        val noise = Mat(h, w, CvType.CV_8U)
        Core.randn(noise, 10.0, 4.0)
        Core.add(image, noise, image)

        val found = MarkerFinder().find(image, f, f, w / 2.0, h / 2.0, side, pose.up)
        assertEquals("знайдено міток, відстань ${(center - eye).length}", 1, found.size)
        val sight = MarkerFinder.toSight(found[0], pose, 0)
        assertEquals(7, sight.id)
        assertEquals(floor, sight.floor)
        val miss = (sight.pos - center).length * 100
        assertTrue("похибка місця $miss см, eye $eye roll $roll, знайдено ${sight.pos}, у камері ${found[0].pos}, err ${found[0].error}", miss < maxCm)
        if (!sight.sure) return
        sureCount++
        val turn = Math.toDegrees(wrapAngle(sight.dir - (if (floor) top else normal).azimuth))
        assertTrue("похибка повороту $turn°", Math.abs(turn) < 8)
    }

    @Test
    fun findsMarkers() {
        nu.pattern.OpenCV.loadLocally()
        val y = Vec(0.0, 1.0, 0.0)
        val wall = Vec(0.0, 0.0, 1.0)
        for (roll in listOf(0.0, 90.0, -90.0, 20.0)) {
            check(Vec(0.0, 0.5, 0.0), wall, y, Vec(0.0, 0.5, 1.5), Vec(0.0, 0.5, 0.0), roll, false, 3.0)
            check(Vec(0.0, 0.5, 0.0), wall, y, Vec(1.2, 1.3, 2.0), Vec(0.1, 0.6, 0.0), roll, false, 6.0)
            check(Vec(0.0, 0.5, 0.0), wall, y, Vec(-0.8, 0.5, 3.2), Vec(0.2, 0.5, 0.0), roll, false, 12.0)
            check(Vec(0.0, 0.0, 0.0), y, unit(Vec(0.3, 0.0, -1.0)), Vec(0.0, 0.8, 1.0), Vec(0.0, 0.0, 0.0), roll, true, 4.0)
        }
        // зблизька і збоку поворот має вимірюватись надійно
        assertTrue("надійних поворотів $sureCount з 16", sureCount >= 8)
        // стіна, що дивиться на +X
        check(Vec(0.0, 0.5, 0.0), Vec(1.0, 0.0, 0.0), y, Vec(2.0, 1.0, 0.7), Vec(0.0, 0.6, 0.0), 90.0, false, 6.0)
        assertEquals(PI / 2, Vec(1.0, 0.0, 0.0).azimuth, 1e-9)
    }
}
