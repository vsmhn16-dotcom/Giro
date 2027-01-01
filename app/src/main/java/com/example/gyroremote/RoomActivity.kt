package com.example.gyroremote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

/**
 * Телефон рахує своє місце в кімнаті, впізнає мітки ArUco, запам'ятовує точки, показує
 * дорогу до них і везе туди робота.
 *
 * Мотори вмикає лише палець, галочкою "Нога є". Поки робот їде сам, будь-який дотик до
 * екрана або кнопка гучності - стоп. Закрили екран, згасла камера чи зник зв'язок -
 * команди перестають іти, і плата зупиняє робота сама.
 */
class RoomActivity : AppCompatActivity(), GLSurfaceView.Renderer {

    private companion object {
        const val DETECT_EVERY_MS = 150L
        const val SHOW_MARKER_MS = 700L
    }

    private lateinit var surface: GLSurfaceView
    private lateinit var overlay: RoomOverlay
    private lateinit var map: RoomMapView
    private lateinit var status: TextView
    private lateinit var guide: TextView
    private var mapBig = false
    private lateinit var foot: CheckBox
    private var syncingFoot = false

    private val tracker = RoomTracker()
    private lateinit var store: MapStore
    private var target: MapPoint? = null

    private val pilot = Pilot()
    private var holding = false                 // автопілот уже вмикали: між поїздками тримаємо робота на місці
    private val beeper by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }
    private var beeped = 0
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            drive()
            ticker.postDelayed(this, 100)
        }
    }
    private val seen = HashMap<Int, MarkerSight>()
    private var notice = ""
    private var noticeUntil = 0L

    @Volatile private var session: Session? = null
    private var installAsked = false
    private var cameraAsked = false
    private var running = false
    private var openCvReady = false

    // потік GL
    private val picture = CameraPicture()
    private var viewWidth = 1
    private var viewHeight = 1
    @Volatile private var displayChanged = true
    private var lastDetectMs = 0L

    // пошук міток іде у своєму потоці, щоб відео не смикалось
    private val worker = Executors.newSingleThreadExecutor()
    private val detecting = AtomicBoolean(false)
    private val finder by lazy { MarkerFinder() }
    @Volatile private var markerSide = 0.15
    private val framePosted = AtomicBoolean(false)

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) status.text = "Без дозволу на камеру нічого не вийде. Дай його: Меню → Дозволи"
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            displayChanged = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = MapStore(this)
        store.load(tracker)
        store.loadPilot(pilot)
        markerSide = store.markerMm / 1000.0
        tracker.startSession()
        openCvReady = OpenCVLoader.initLocal()
        buildScreen()
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, null)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildScreen() {
        val root = FrameLayout(this)
        surface = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setRenderer(this@RoomActivity)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        overlay = RoomOverlay(this)
        map = RoomMapView(this)
        map.setOnClickListener {
            mapBig = !mapBig
            placeMap()
        }
        status = label(14f)
        guide = label(20f).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        val match = FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        root.addView(surface, FrameLayout.LayoutParams(match, match))
        root.addView(overlay, FrameLayout.LayoutParams(match, match))
        root.addView(map)
        root.addView(status, FrameLayout.LayoutParams(match, wrap, Gravity.TOP))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottom.addView(guide, LinearLayout.LayoutParams(match, wrap))
        bottom.addView(driveRow(), LinearLayout.LayoutParams(match, wrap))
        val row = LinearLayout(this)
        fun button(title: String, action: () -> Unit) = row.addView(
            MaterialButton(this).apply {
                text = title
                textSize = 13f
                isAllCaps = false
                setPadding(dp(2), 0, dp(2), 0)
                setOnClickListener { action() }
            },
            LinearLayout.LayoutParams(0, dp(56), 1f).apply { setMargins(dp(2), 0, dp(2), 0) }
        )
        button("+ Точка") { askNewPoint() }
        button("Куди йти") { askTarget() }
        button("Перевірка") { askCheck() }
        button("Меню") { showMenu() }
        bottom.addView(row, LinearLayout.LayoutParams(match, wrap))
        root.addView(bottom, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))
        setContentView(root)
        placeMap()
        status.text = "Запускаю камеру..."
    }

    private fun driveRow(): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xB0000000.toInt())
        }
        foot = CheckBox(this).apply {
            text = "Нога є"
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            isSaveEnabled = false
            setOnCheckedChangeListener { _, on -> if (!syncingFoot) askMotors(on) }
        }
        row.addView(foot, LinearLayout.LayoutParams(0, dp(60), 1f).apply { marginStart = dp(8) })
        fun big(title: String, color: Int, weight: Float, action: () -> Unit) = row.addView(
            MaterialButton(this).apply {
                text = title
                textSize = 17f
                isAllCaps = false
                backgroundTintList = ColorStateList.valueOf(color)
                setTextColor(0xFFFFFFFF.toInt())
                setOnClickListener { action() }
            },
            LinearLayout.LayoutParams(0, dp(60), weight).apply { setMargins(dp(4), 0, dp(4), 0) }
        )
        big("Їхати", 0xFF2E7D32.toInt(), 1f) { askDrive() }
        big("СТОП", 0xFFD32F2F.toInt(), 1.2f) { stopDriving("Зупинено") }
        return row
    }

    private fun label(size: Float) = TextView(this).apply {
        textSize = size
        setTextColor(0xFFFFFFFF.toInt())
        setBackgroundColor(0xB0000000.toInt())
        setPadding(dp(10), dp(6), dp(10), dp(6))
    }

    private fun placeMap() {
        val side = resources.displayMetrics.let { minOf(it.widthPixels, it.heightPixels) }
        val size = if (mapBig) side * 9 / 10 else dp(130)
        map.layoutParams = FrameLayout.LayoutParams(size, size, if (mapBig) Gravity.CENTER else Gravity.END or Gravity.TOP)
            .apply { if (!mapBig) setMargins(0, dp(96), dp(8), 0) }
    }

    // ==================== Їзда ====================

    private fun askMotors(on: Boolean) {
        val send = Board.send
        if (send == null || !Board.online) {
            toast("Плата не підключена. Повернись на головний екран і підключи її")
        } else {
            if (!on) {
                pilot.stop("")
                holding = false
                Board.release()
            }
            Board.notice = ""
            send("F:${if (on) 1 else 0}\n")
        }
        showMotors()                             // галочка показує стан плати, а не бажання
    }

    private fun showMotors() {
        val on = Board.online && Board.motors
        if (foot.isChecked == on) return
        syncingFoot = true
        foot.isChecked = on
        syncingFoot = false
    }

    private fun stopDriving(why: String) {
        if (pilot.active) {
            pilot.stop(why)
            say(why)
        } else if (holding) {                    // вже стоїть - другий СТОП повністю віддає робота материнці
            holding = false
            Board.release()
            say("Автопілот вимкнено, баланс тримає материнка")
        }
        drive()                                  // нульова команда йде відразу, не чекаючи черги
    }

    /** Чому зараз їхати не можна; null - можна. */
    private fun whyNotDrive(): String? = when {
        !Board.online -> "Плата не підключена. Повернись на головний екран і підключи її"
        Board.mode != Board.MODE_STICKS -> "На головному екрані вибери режим «1 гіроплата + стіки»"
        !Board.motors -> "Постав робота рівно і увімкни галочку «Нога є»"
        !Board.wheelsKnown -> "Плата ще не знає напрямку коліс. Поїздь стіком прямо вперед-назад кілька разів"
        else -> null
    }

    private fun askDrive() {
        whyNotDrive()?.let {
            toast(it)
            return
        }
        if (!ready()) return
        if (!pilot.learned) {
            AlertDialog.Builder(this).setTitle("Спершу вивчу рух")
                .setMessage("Робот трохи повернеться на місці, потім проїде до пів метра вперед або назад. Так телефон дізнається, де в робота перед.\n\nЗвільни метр навколо і стій поруч. Зупинити: торкнись екрана будь-де.")
                .setPositiveButton("Почати") { _, _ -> start { pilot.learn(it) } }
                .setNegativeButton("Не зараз", null).show()
            return
        }
        val names = listOf("1 метр прямо") + tracker.points.map {
            String.format(Locale.US, "%s  (%.1f м)", it.name, tracker.position.floorDistance(it.pos))
        }
        choose("Куди їхати?", names) { i ->
            val p = tracker.points.getOrNull(i - 1)
            target = p
            val goal = p?.pos ?: (tracker.position + Vec(Math.sin(tracker.heading), 0.0, Math.cos(tracker.heading)))
            start { pilot.driveTo(goal, it) }
        }
    }

    private fun start(action: (Long) -> Unit) {
        whyNotDrive()?.let {
            toast(it)
            return
        }
        holding = true
        beeped = 0
        Board.notice = ""
        action(SystemClock.elapsedRealtime())
    }

    /** 10 разів на секунду: що робити роботу просто зараз. */
    private fun drive() {
        showMotors()
        val now = SystemClock.elapsedRealtime()
        if (!running || !Board.online || !Board.motors) {
            if (pilot.active) {
                pilot.stop(if (!Board.online) "Стоп: зник зв'язок із платою" else Board.notice.ifEmpty { "Стоп: мотори вимкнено" })
                say(pilot.message)
            }
            if (!Board.motors) holding = false
            Board.release()
            return
        }
        if (!holding) return
        val was = pilot.mode
        if (was != Pilot.Mode.IDLE && was != Pilot.Mode.COUNTDOWN) {
            val problem = if (!Board.autoAnswers) "Плата не відповідає автопілоту. Чи прошита нова прошивка?" else Board.autoProblem()
            if (problem != null) {
                pilot.stop("Стоп. $problem")
                say(pilot.message)
            }
        }
        val order = pilot.step(now)
        Board.drive(order)
        if (pilot.mode == Pilot.Mode.COUNTDOWN) {
            val left = pilot.secondsToStart(now)
            if (left != beeped) {
                beeped = left
                beep(ToneGenerator.TONE_PROP_BEEP)
            }
        } else if (was == Pilot.Mode.COUNTDOWN) {
            beep(ToneGenerator.TONE_PROP_BEEP2)
        }
        if (was != Pilot.Mode.IDLE && !pilot.active) {          // щойно закінчили
            say(pilot.message)
            beep(if (pilot.arrived) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK)
            store.savePilot(pilot)
        }
    }

    private fun beep(tone: Int) {
        try {
            beeper.startTone(tone, 200)
        } catch (_: RuntimeException) {
            // без звуку їхати можна
        }
    }

    private fun driveText(now: Long): String? = when (pilot.mode) {
        Pilot.Mode.IDLE -> null
        Pilot.Mode.COUNTDOWN -> "Рушаю через ${pilot.secondsToStart(now)}. Дотик до екрана - стоп"
        Pilot.Mode.DRIVE -> String.format(Locale.US, "Їду, %.1f км/год. Дотик до екрана - стоп", abs(Board.speedKmh))
        else -> "Вивчаю рух. Дотик до екрана - стоп"
    }

    /** Поки робот їде сам, дотик будь-куди - це стоп, і більше нічого. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && pilot.active) {
            stopDriving("Зупинено дотиком")
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (pilot.active && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            stopDriving("Зупинено кнопкою")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ==================== Запуск і зупинка камери ====================

    override fun onResume() {
        super.onResume()
        if (session == null && !createSession()) return
        try {
            session!!.resume()
        } catch (_: CameraNotAvailableException) {
            session!!.close()
            session = null
            status.text = "Камера зайнята іншою програмою. Закрий її і відкрий цей екран ще раз"
            return
        }
        running = true
        displayChanged = true
        tracker.forgetSights()
        surface.onResume()
        ticker.removeCallbacks(tick)
        ticker.post(tick)
    }

    override fun onPause() {
        super.onPause()
        pilot.stop("")
        holding = false
        Board.release()
        ticker.removeCallbacks(tick)
        if (running) {
            // спершу зупиняємо малювання: воно звертається до сесії
            surface.onPause()
            session?.pause()
            running = false
        }
    }

    override fun onDestroy() {
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        worker.shutdown()
        beeper.release()
        session?.close()
        session = null
        super.onDestroy()
    }

    private fun createSession(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Потрібен дозвіл на камеру"
            if (!cameraAsked) {
                cameraAsked = true
                askCamera.launch(Manifest.permission.CAMERA)     // після відповіді знову буде onResume
            }
            return false
        }
        try {
            if (ArCoreApk.getInstance().requestInstall(this, !installAsked) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                installAsked = true
                return false
            }
            val s = Session(this)
            s.configure(Config(s).apply {
                setFocusMode(Config.FocusMode.AUTO)
                setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE)
                setPlaneFindingMode(Config.PlaneFindingMode.DISABLED)
                setLightEstimationMode(Config.LightEstimationMode.DISABLED)
            })
            // чим чіткіший знімок, тим далі видно мітки; понад 1280 лише гріє телефон
            s.getSupportedCameraConfigs(CameraConfigFilter(s))
                .filter { it.imageSize.width <= 1280 }
                .maxByOrNull { it.imageSize.width * it.imageSize.height }
                ?.let { s.cameraConfig = it }
            session = s
            return true
        } catch (_: UnavailableUserDeclinedInstallationException) {
            status.text = "Потрібні «Сервіси Google Play для AR». Встанови їх з Google Play"
        } catch (_: UnavailableDeviceNotCompatibleException) {
            status.text = "Цей телефон не підтримує ARCore"
        } catch (e: Exception) {
            status.text = "AR не запустився: ${e.javaClass.simpleName} ${e.message ?: ""}"
        }
        return false
    }

    // ==================== Потік GL ====================

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        picture.create()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewWidth = width
        viewHeight = height
        displayChanged = true
    }

    private class Shot(val world: Vec, val direction: Double, val matrix: FloatArray)

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val s = session ?: return
        try {
            if (displayChanged) {
                displayChanged = false
                @Suppress("DEPRECATION")
                s.setDisplayGeometry(windowManager.defaultDisplay.rotation, viewWidth, viewHeight)
            }
            s.setCameraTextureName(picture.texture)
            val frame = s.update()
            picture.draw(frame)

            val camera = frame.camera
            if (camera.trackingState != TrackingState.TRACKING) {
                val why = camera.trackingFailureReason
                post { onLost(why) }
                return
            }
            val view = FloatArray(16)
            val projection = FloatArray(16)
            val both = FloatArray(16)
            camera.getViewMatrix(view, 0)
            camera.getProjectionMatrix(projection, 0, 0.05f, 100f)
            Matrix.multiplyMM(both, 0, projection, 0, view, 0)

            val pose = camera.displayOrientedPose
            val back = pose.zAxis
            val up = pose.yAxis
            // дивимось майже прямо в підлогу чи стелю - напрямок показує верх екрана
            val forward = if (abs(back[1]) < 0.9f) Vec(-back[0].toDouble(), 0.0, -back[2].toDouble())
            else Vec(up[0].toDouble(), 0.0, up[2].toDouble()) * (if (back[1] > 0) 1.0 else -1.0)
            val shot = Shot(Vec(pose.tx().toDouble(), pose.ty().toDouble(), pose.tz().toDouble()), forward.azimuth, both)
            post { onShot(shot) }

            val now = SystemClock.elapsedRealtime()
            if (openCvReady && now - lastDetectMs >= DETECT_EVERY_MS && detecting.compareAndSet(false, true)) {
                lastDetectMs = now
                if (!startDetection(frame, now)) detecting.set(false)
            }
        } catch (_: CameraNotAvailableException) {
            runOnUiThread { status.text = "Камера недоступна. Відкрий цей екран ще раз" }
        } catch (_: Exception) {
            // один зіпсований кадр не повинен закривати застосунок
        }
    }

    /** Не даємо головному потоку назбирати чергу кадрів: наступний - лише після попереднього. */
    private fun post(action: () -> Unit) {
        if (!framePosted.compareAndSet(false, true)) return
        runOnUiThread {
            framePosted.set(false)
            if (!isFinishing) action()
        }
    }

    private fun startDetection(frame: com.google.ar.core.Frame, now: Long): Boolean {
        val image = try {
            frame.acquireCameraImage()
        } catch (_: NotYetAvailableException) {
            return false
        }
        val w: Int
        val h: Int
        val grey: ByteArray
        image.use {
            w = it.width
            h = it.height
            val plane = it.planes[0]                 // яскравість: кольори міткам не потрібні
            val source = plane.buffer
            grey = ByteArray(w * h)
            for (y in 0 until h) {
                source.position(y * plane.rowStride)
                source.get(grey, y * w, w)
            }
        }
        val matrix = FloatArray(16)
        frame.camera.pose.toMatrix(matrix, 0)
        val k = frame.camera.imageIntrinsics
        val f = k.focalLength
        val c = k.principalPoint
        val side = markerSide
        worker.execute {
            try {
                val mat = Mat(h, w, CvType.CV_8UC1)
                mat.put(0, 0, grey)
                val pose = CameraPose(matrix)
                val sights = finder.find(mat, f[0].toDouble(), f[1].toDouble(), c[0].toDouble(), c[1].toDouble(), side, pose.up)
                    .filter { it.error < 3 }
                    .map { MarkerFinder.toSight(it, pose, now) }
                mat.release()
                if (sights.isNotEmpty()) runOnUiThread { if (!isFinishing) onSights(sights) }
            } catch (_: Exception) {
            } finally {
                detecting.set(false)
            }
        }
        return true
    }

    // ==================== Головний потік ====================

    private fun onSights(sights: List<MarkerSight>) {
        for (s in sights) {
            seen[s.id] = s
            val added = tracker.onSight(s) ?: continue
            store.save(tracker)
            say("Записав нову мітку ${added.id}" + if (added.floor) " (на підлозі)" else " (на стіні)")
        }
    }

    private fun say(s: String) {
        notice = s
        noticeUntil = SystemClock.elapsedRealtime() + 4000
    }

    private fun onLost(why: TrackingFailureReason) {
        status.text = when (why) {
            TrackingFailureReason.INSUFFICIENT_LIGHT -> "Темно. Увімкни світло"
            TrackingFailureReason.EXCESSIVE_MOTION -> "Надто швидко. Рухай телефон повільніше"
            TrackingFailureReason.INSUFFICIENT_FEATURES -> "Нема за що зачепитись. Покажи меблі чи кут кімнати, не голу стіну"
            TrackingFailureReason.CAMERA_UNAVAILABLE -> "Камера зайнята іншою програмою"
            else -> "Оглядаюсь. Повільно поводи телефоном у боки"
        }
        guide.visibility = View.GONE
        overlay.show(tracker, target, emptyList(), null)
    }

    private fun onShot(shot: Shot) {
        tracker.onCamera(shot.world, shot.direction)
        val now = SystemClock.elapsedRealtime()
        if (tracker.located) pilot.onPose(tracker.position, tracker.heading, now)
        val visible = seen.values.filter { now - it.ms < SHOW_MARKER_MS }
        overlay.show(tracker, target, visible, shot.matrix)
        map.show(tracker, target)

        val lines = mutableListOf<String>()
        if (!openCvReady) lines += "Пошук міток не запустився"
        driveText(now)?.let { lines += it }
        if (Board.notice.isNotEmpty() && !Board.motors) lines += Board.notice
        lines += when {
            now < noticeUntil && notice.isNotEmpty() -> notice
            !tracker.located && visible.isNotEmpty() -> "Бачу мітку. Підійди ближче, до 2 м"
            !tracker.located -> "Покажи камері будь-яку мітку з карти"
            visible.isEmpty() -> "Знаю, де я. Міток у кадрі нема"
            else -> "Знаю, де я. Бачу: " + visible.joinToString { tracker.markers[it.id]?.name ?: "нова ${it.id}" }
        }
        lines += String.format(Locale.US, "Пройдено %.1f м, міток %d, точок %d", tracker.walked, tracker.markers.size, tracker.points.size) +
            if (tracker.correction > 0.005) String.format(Locale.US, ", мітка поправила на %.0f см", tracker.correction * 100) else ""
        status.text = lines.joinToString("\n")

        val goal = target
        if (goal == null || !tracker.located) {
            guide.visibility = View.GONE
        } else {
            val g = tracker.guideTo(goal.pos)
            guide.visibility = View.VISIBLE
            guide.text = if (g.distance < 0.3) "«${goal.name}»: на місці"
            else String.format(Locale.US, "«%s»: %.1f м, %s", goal.name, g.distance, turnText(g.turn))
        }
    }

    private fun turnText(turn: Double): String {
        val deg = Math.round(Math.toDegrees(abs(turn)))
        return when {
            deg < 10 -> "прямо"
            deg > 150 -> "позаду"
            turn > 0 -> "ліворуч $deg°"
            else -> "праворуч $deg°"
        }
    }

    // ==================== Кнопки ====================

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun ready(): Boolean {
        if (running && tracker.located) return true
        toast("Спершу телефон має зрозуміти, де він. Дивись підказку зверху")
        return false
    }

    private fun askText(title: String, start: String, number: Boolean = false, done: (String) -> Unit) {
        val field = EditText(this).apply {
            setText(start)
            setSelection(start.length)
            inputType = if (number) InputType.TYPE_CLASS_NUMBER
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
        }
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("Зберегти") { _, _ ->
                val s = field.text.toString().trim()
                if (s.isNotEmpty()) done(s)
            }
            .setNegativeButton("Скасувати", null).show()
    }

    private fun choose(title: String, names: List<String>, done: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setItems(names.toTypedArray()) { _, i -> done(i) }
            .setNegativeButton("Закрити", null).show()
    }

    private fun askNewPoint() {
        if (!ready()) return
        // місце запам'ятовуємо зараз: поки друкують назву, рука може зрушити
        val p = tracker.addPoint("А")
        val free = ('А'..'Я').map { it.toString() }.firstOrNull { n -> tracker.points.none { it !== p && it.name == n } } ?: "Точка"
        p.name = free
        store.save(tracker)
        if (tracker.markers.isEmpty()) toast("Міток на карті ще нема: без них точка зникне, коли закриєш цей екран")
        askText("Точку записано. Як назвати?", free) {
            p.name = it
            store.save(tracker)
        }
    }

    private fun askTarget() {
        if (!ready()) return
        if (tracker.points.isEmpty()) {
            toast("Точок ще нема. Стань на місце і натисни «+ Точка»")
            return
        }
        choose("Куди йти?", tracker.points.map { it.name } + "Нікуди, прибрати стрілку") { i ->
            target = tracker.points.getOrNull(i)
        }
    }

    private fun askCheck() {
        if (!ready()) return
        if (tracker.points.isEmpty()) {
            toast("Спершу запиши точку кнопкою «+ Точка»")
            return
        }
        // число беремо в мить натискання, доки телефон лежить на місці
        val results = tracker.points.map { it to tracker.errorTo(it) }
        choose("Телефон лежить точно на точці. Якій?", tracker.points.map { it.name }) { i ->
            val (p, e) = results[i]
            val raw = e.second?.let { String.format(Locale.US, "\n\nБез міток, лише рух телефона: %.0f см", it * 100) } ?: ""
            AlertDialog.Builder(this).setTitle("Похибка на точці «${p.name}»")
                .setMessage(String.format(Locale.US, "За картою ти за %.0f см від неї.%s\n\nПройдено %.1f м", e.first * 100, raw, tracker.walked))
                .setPositiveButton("Добре", null).show()
        }
    }

    private fun showMenu() {
        choose(
            "Меню",
            listOf("Мітки (${tracker.markers.size})", "Точки (${tracker.points.size})", "Розмір мітки: ${store.markerMm} мм", "Дозволи", "Нова карта (стерти все)",
                String.format(Locale.US, "Швидкість: %.1f км/год", pilot.maxSpeed * 0.036), "Вивчити рух заново",
                "Сила автопілота: " + if (Board.autoDegrees > 0) "${Board.autoDegrees}°" else "невідомо")
        ) { i ->
            when (i) {
                0 -> showMarkers()
                1 -> showPoints()
                2 -> askText("Сторона чорного квадрата, мм", store.markerMm.toString(), true) { s ->
                    val mm = s.toIntOrNull()
                    if (mm == null || mm !in 30..500) {
                        toast("Від 30 до 500 мм")
                    } else {
                        store.markerMm = mm
                        markerSide = mm / 1000.0
                        tracker.forgetSights()
                        store.save(tracker)
                        if (tracker.markers.isNotEmpty()) toast("Записані мітки міряні старим розміром. Краще зроби нову карту")
                    }
                }
                5 -> {
                    val speeds = listOf(14.0, 20.0, 28.0, 40.0, 55.0)
                    choose("Найбільша швидкість", speeds.map { String.format(Locale.US, "%.1f км/год", it * 0.036) }) { k ->
                        pilot.maxSpeed = speeds[k]
                        store.savePilot(pilot)
                    }
                }
                7 -> {
                    val send = Board.send
                    if (send == null || Board.autoDegrees == 0) {
                        toast("Підключи плату з новою прошивкою")
                    } else {
                        val degrees = listOf(8, 12, 15, 18, 21, 25)
                        choose("Найбільший кут автопілота", degrees.map { "$it°" + if (it == 15) " (звичайно)" else "" }) { k ->
                            send("H:${degrees[k]}\n")
                        }
                    }
                }
                6 -> {
                    pilot.forwardSign = 0
                    pilot.leftSign = 0
                    store.savePilot(pilot)
                    toast("Натисни «Їхати», і робот вивчить рух заново")
                }
                3 -> startActivity(Intent(this, PermissionsActivity::class.java))
                4 -> AlertDialog.Builder(this).setTitle("Стерти карту?")
                    .setMessage("Зникнуть усі мітки й точки. Повернути їх не можна.")
                    .setPositiveButton("Стерти") { _, _ ->
                        tracker.clear()
                        target = null
                        seen.clear()
                        store.save(tracker)
                    }
                    .setNegativeButton("Ні", null).show()
            }
        }
    }

    private fun showMarkers() {
        val all = tracker.markers.values.toList()
        if (all.isEmpty()) {
            toast("Міток ще нема. Наведи камеру на мітку з 1-2 м")
            return
        }
        choose("Мітки", all.map { "${it.id}: ${it.name}" + if (it.floor) " (підлога)" else "" }) { i ->
            val m = all[i]
            choose(m.name, listOf("Перейменувати", "Видалити")) { action ->
                if (action == 0) {
                    askText("Назва мітки ${m.id}", m.name) {
                        m.name = it
                        store.save(tracker)
                    }
                } else {
                    tracker.markers.remove(m.id)
                    store.save(tracker)
                }
            }
        }
    }

    private fun showPoints() {
        if (tracker.points.isEmpty()) {
            toast("Точок ще нема")
            return
        }
        choose("Точки", tracker.points.map { it.name }) { i ->
            val p = tracker.points[i]
            choose(p.name, listOf("Перейменувати", "Видалити")) { action ->
                if (action == 0) {
                    askText("Назва точки", p.name) {
                        p.name = it
                        store.save(tracker)
                    }
                } else {
                    tracker.points.remove(p)
                    if (target === p) target = null
                    store.save(tracker)
                }
            }
        }
    }
}
