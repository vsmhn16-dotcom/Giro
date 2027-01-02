package com.example.gyroremote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.util.concurrent.Executor
import kotlin.math.atan
import kotlin.math.max

/**
 * Показує відео з іншої камери телефона, зазвичай ширококутної.
 * Місце в кімнаті рахує тільки основна камера (так влаштований ARCore), тож тут лише перегляд.
 */
class WideCamera(private val context: Context, private val view: TextureView, private val failed: (String) -> Unit) {

    /** physical - номер об'єктива всередині спільної камери; degrees - кут огляду по довшій стороні. */
    class Lens(val id: String, val physical: String?, val degrees: Int, val main: Boolean)

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var lens: Lens? = null
    private var size = Size(1280, 720)

    /** Задні камери, які телефон дозволяє відкрити, від найширшої. */
    fun lenses(): List<Lens> {
        val listed = try {
            manager.cameraIdList.toList()
        } catch (_: CameraAccessException) {
            emptyList()
        }
        val out = ArrayList<Lens>()
        val first = listed.firstOrNull { back(it) != null }
        // Xiaomi ховає додаткові камери зі списку, але деякі відкриває за номером
        for (id in listed + (0..9).map { "$it" } + (20..25).map { "$it" } + (60..63).map { "$it" }) {
            if (out.any { it.id == id }) continue
            val c = back(id) ?: continue
            out += Lens(id, null, angle(c) ?: continue, id == first)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) for (p in c.physicalCameraIds) {
                val a = back(p)?.let { angle(it) } ?: continue
                out += Lens(id, p, a, false)
            }
        }
        // той самий об'єктив може бути під кількома номерами
        return out.sortedByDescending { it.main }.distinctBy { it.degrees / 4 }.sortedByDescending { it.degrees }
    }

    private fun back(id: String): CameraCharacteristics? = try {
        manager.getCameraCharacteristics(id).takeIf {
            it.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                it.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)?.isNotEmpty() == true
        }
    } catch (_: Exception) {
        null                                                // такого номера нема або його закрито
    }

    private fun angle(c: CameraCharacteristics): Int? {
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
        val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        if (f <= 0 || s.width <= 0) return null
        return Math.toDegrees(2.0 * atan(s.width / 2.0 / f)).toInt()
    }

    fun open(l: Lens) {
        close()
        lens = l
        if (view.isAvailable) start() else view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = start()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = fit()
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun start() {
        val l = lens ?: return
        val sizes = back(l.physical ?: l.id)?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java) ?: return failed("Ця камера не дає відео")
        size = sizes.filter { it.width <= 1920 && it.width * 9 == it.height * 16 }.maxByOrNull { it.width }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width } ?: sizes[0]
        fit()
        try {
            manager.openCamera(l.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (lens !== l) return d.close()        // поки відкривалась, вибрали іншу
                    device = d
                    preview(d, l)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device === d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device === d) device = null
                    failed("Камера не відкрилась, код $error")
                }
            }, main)
        } catch (e: Exception) {
            failed("Телефон не дає відкрити цю камеру")
        }
    }

    private fun preview(d: CameraDevice, l: Lens) {
        val texture = view.surfaceTexture ?: return
        texture.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(texture)
        val request = try {
            d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(surface) }
        } catch (_: Exception) {
            return failed("Камера не показує відео")       // її вже закрили або забрала інша програма
        }
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (device !== d) return
                session = s
                request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                try {
                    s.setRepeatingRequest(request.build(), null, main)
                } catch (_: Exception) {
                    failed("Камера не показує відео")
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) = failed("Камера не показує відео")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val output = OutputConfiguration(surface)
                l.physical?.let { output.setPhysicalCameraId(it) }
                d.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(output), Executor { main.post(it) }, callback)
                )
            } else {
                @Suppress("DEPRECATION")
                d.createCaptureSession(listOf(surface), callback, main)
            }
        } catch (_: Exception) {
            failed("Камера не показує відео")
        }
    }

    /** Відео на весь екран без спотворень, у будь-якому положенні телефона. */
    fun fit() {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0 || h <= 0) return
        @Suppress("DEPRECATION")
        val rotation = (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.rotation
        val m = Matrix()
        val long = size.width.toFloat()
        val short = size.height.toFloat()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val buffer = RectF(0f, 0f, short, long)
            buffer.offset(w / 2 - buffer.centerX(), h / 2 - buffer.centerY())
            m.setRectToRect(RectF(0f, 0f, w, h), buffer, Matrix.ScaleToFit.FILL)
            val k = max(h / short, w / long)
            m.postScale(k, k, w / 2, h / 2)
            m.postRotate(90f * (rotation - 2), w / 2, h / 2)
        } else {
            val k = max(w / short, h / long)
            m.setScale(short * k / w, long * k / h, w / 2, h / 2)
            if (rotation == Surface.ROTATION_180) m.postRotate(180f, w / 2, h / 2)
        }
        view.setTransform(m)
    }

    fun close() {
        lens = null
        session = null
        device?.close()
        device = null
    }
}
