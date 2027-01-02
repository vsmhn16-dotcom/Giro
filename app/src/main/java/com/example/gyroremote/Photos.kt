package com.example.gyroremote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** Фото точок: з кадру камери робимо знімок і порівнюємо два знімки одного місця. */
object Photos {
    /** Копія кадру: сам кадр треба негайно віддати ARCore. */
    class Raw(val nv21: ByteArray, val width: Int, val height: Int, val degrees: Int)

    fun copy(image: Image, degrees: Int): Raw {
        val w = image.width
        val h = image.height
        val out = ByteArray(w * h * 3 / 2)
        val y = image.planes[0]
        for (r in 0 until h) {
            y.buffer.position(r * y.rowStride)
            y.buffer.get(out, r * w, w)
        }
        val u = image.planes[1]
        val v = image.planes[2]
        var i = w * h
        for (r in 0 until h / 2) for (c in 0 until w / 2) {
            out[i++] = v.buffer.get(r * v.rowStride + c * v.pixelStride)
            out[i++] = u.buffer.get(r * u.rowStride + c * u.pixelStride)
        }
        return Raw(out, w, h, degrees)
    }

    /** Знімок як є, без повороту: за ним шукаємо місце камери. */
    fun save(r: Raw, to: OutputStream) {
        YuvImage(r.nv21, ImageFormat.NV21, r.width, r.height, null).compressToJpeg(Rect(0, 0, r.width, r.height), 95, to)
    }

    /** Яскравість знімка для OpenCV. */
    fun grey(r: Raw) = Mat(r.height, r.width, CvType.CV_8UC1).also { it.put(0, 0, r.nv21.copyOf(r.width * r.height)) }

    fun grey(b: Bitmap): Mat = Mat().also {
        Utils.bitmapToMat(b, it)
        Imgproc.cvtColor(it, it, Imgproc.COLOR_RGBA2GRAY)
    }

    fun bitmap(r: Raw): Bitmap {
        val jpeg = ByteArrayOutputStream()
        YuvImage(r.nv21, ImageFormat.NV21, r.width, r.height, null).compressToJpeg(Rect(0, 0, r.width, r.height), 92, jpeg)
        val b = BitmapFactory.decodeByteArray(jpeg.toByteArray(), 0, jpeg.size())
        if (r.degrees == 0) return b
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(r.degrees.toFloat()) }, true)
    }

    /** same: 2 - те саме місце, 1 - схоже, 0 - інше; points - скільки деталей збіглось. */
    class Match(val same: Int, val points: Int)

    fun compare(a: Bitmap, b: Bitmap): Match {
        val orb = ORB.create(1500)
        fun find(p: Bitmap): Pair<MatOfKeyPoint, Mat> {
            val small = Mat()
            Utils.bitmapToMat(p, small)
            Imgproc.cvtColor(small, small, Imgproc.COLOR_RGBA2GRAY)
            val k = 800.0 / maxOf(small.cols(), small.rows())
            if (k < 1) Imgproc.resize(small, small, org.opencv.core.Size(), k, k, Imgproc.INTER_AREA)
            val points = MatOfKeyPoint()
            val about = Mat()
            orb.detectAndCompute(small, Mat(), points, about)
            return points to about
        }

        val (pa, da) = find(a)
        val (pb, db) = find(b)
        if (da.rows() < 10 || db.rows() < 10) return Match(0, 0)
        val pairs = ArrayList<MatOfDMatch>()
        BFMatcher.create(Core.NORM_HAMMING).knnMatch(da, db, pairs, 2)
        val good = pairs.map { it.toArray() }.filter { it.size == 2 && it[0].distance < 0.75f * it[1].distance }.map { it[0] }
        if (good.size < 8) return Match(0, good.size)
        val ka = pa.toArray()
        val kb = pb.toArray()
        val from = MatOfPoint2f(*good.map { ka[it.queryIdx].pt }.toTypedArray<Point>())
        val to = MatOfPoint2f(*good.map { kb[it.trainIdx].pt }.toTypedArray<Point>())
        val mask = MatOfByte()
        // випадкові збіги не складаються в одну сцену, справжні - складаються
        Calib3d.findFundamentalMat(from, to, Calib3d.FM_RANSAC, 2.0, 0.99, 2000, mask)
        val inliers = if (mask.empty()) 0 else Core.countNonZero(mask)
        return Match(if (inliers >= 40 && inliers > good.size / 2) 2 else if (inliers >= 20) 1 else 0, inliers)
    }
}
