package com.example.gyroremote

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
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
import java.io.File
import java.io.IOException
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin

/**
 * Екран камери: телефон рахує своє місце в кімнаті, веде робота до точок і по периметру,
 * слухає голос і стежить за перешкодами.
 *
 * Мотори вмикає лише палець, кнопкою "Нога". Поки робот їде сам, будь-який дотик до
 * екрана, кнопка гучності або слово "стоп" - зупинка. Закрили екран, згасла камера чи
 * зник зв'язок - команди перестають іти, і плата зупиняє робота сама.
 */
class RoomActivity : AppCompatActivity(), GLSurfaceView.Renderer {

    private companion object {
        const val DETECT_EVERY_MS = 150L
        val ALL_KINDS = (1 shl Scan.Kind.values().size) - 1
        const val LASSO_HINT = "🧲 Приціл трохи вище за палець. Веди його вздовж краю підлоги, можна йти вздовж стіни. Кут чи метр - і лінія вирівняється"
        const val STRANGE = "Не впізнаю кімнату, тому сам туди не поїду. Поводь мною по стінах."
        val DAYS = listOf("неділя", "понеділок", "вівторок", "середа", "четвер", "п'ятниця", "субота")
        val MONTHS = listOf("січня", "лютого", "березня", "квітня", "травня", "червня", "липня", "серпня", "вересня", "жовтня", "листопада", "грудня")
        const val DEPTH_EVERY_MS = 200L
        const val SENSE_EVERY_MS = 500L                 // місце вже звірено: рідше, щоб телефон не грівся
        const val FLOOR_EVERY_MS = 500L
        const val SHOW_MARKER_MS = 700L
        const val ON = 0xFF2E7D32.toInt()
        const val OFF = 0xB0202020.toInt()
        const val STOP = 0xFFD32F2F.toInt()
        const val PICKED = 0xFF1565C0.toInt()
    }

    private lateinit var surface: GLSurfaceView
    private lateinit var wideView: TextureView
    private lateinit var wide: WideCamera
    private lateinit var overlay: RoomOverlay
    private lateinit var map: RoomMapView
    private lateinit var status: TextView
    private lateinit var confirm: View
    private lateinit var guide: TextView
    private lateinit var editBar: LinearLayout
    private lateinit var mainBar: LinearLayout
    private lateinit var foot: View
    private lateinit var loopButton: View
    private lateinit var parkButton: View
    private lateinit var voiceButton: View
    private lateinit var cameraButton: View
    private lateinit var gridButton: View
    private var mapBig = false

    private val tracker = RoomTracker()
    private lateinit var store: MapStore
    private var target: MapPoint? = null

    private val pilot = Pilot()
    private val driver = Driver(pilot)
    private var lastTask: ((Long) -> Unit)? = null        // що продовжувати після СТОП
    private val beeper = Beeper()
    private val alarms = Alarms()
    private val trip = TripLog()
    private var beeped = 0
    private var footShown: Boolean? = null
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            drive()
            ticker.postDelayed(this, 100)
        }
    }

    // частота кадрів
    private val pace = Pace()
    private var frameMs = 33L
    private var parked = false
    private var drawnMs = 0L
    private var posedMs = 0L
    private val frames = object : Runnable {
        override fun run() {
            ticker.postDelayed(this, nextFrame())
        }
    }
    private val seen = HashMap<Int, MarkerSight>()
    private var notice = ""
    private var noticeUntil = 0L
    private var trackedMs = 0L

    // периметр
    private var clockwise = true
    private var laps = 1

    // парктронік
    private val parkPrefs by lazy { getSharedPreferences("park", Context.MODE_PRIVATE) }
    private val rule = ParkRule()
    private val obstacles = Obstacles()
    @Volatile private var parkOn = false
    private var parkBrake = true
    private var hasDepth = false
    private var obstacle: Double? = null
    private var obstacleMs = 0L
    private var lastDepthStamp = 0L
    private var parkBeepMs = 0L

    // 3D-сітка: сам скан живе лише в потоці worker, решта бачить готову сітку
    private val scan = Scan()
    @Volatile private var mesh: Scan.Mesh? = null
    @Volatile private var scanning = false
    @Volatile private var gridOnVideo = false
    @Volatile private var gridAlpha = 0.6f
    private var scanText: CharSequence = ""
    private val coach = ScanCoach()
    private val probeFinder = ProbeFinder()

    // місце за формою кімнати: звіряє потік worker, решта бере готове
    private val sense = RoomSense()
    @Volatile private var anchors = listOf<Pair<Vec, Vec>>()
    @Volatile private var anchorsMs = 0L
    @Volatile private var locatedNow = false
    @Volatile private var provenNow = false
    @Volatile private var misfit = false                     // видиме не схоже на карту
    private var likeness = 0.0                               // наскільки схоже, 0..1
    private var lastSenseMs = 0L
    private var lostSince = false

    // фото кутів: знімок, який зараз розмічають, і пошук за готовими
    private class CornerShot(val raw: Photos.Raw, val degrees: Int, val glass: Glass, val seat: Seat, val floor: Double, val deep: Deep?)
    @Volatile private var cornerWanted: ((CornerShot) -> Unit)? = null
    @Volatile private var cornerBest: Pair<Double, CornerShot>? = null      // найчіткіший із кількох кадрів
    @Volatile private var cornerShots = 0
    private val corners = CornerFinder()                     // лише потік worker
    @Volatile private var cornerMs = 0L
    @Volatile private var cornerOk = false                   // хоч раз упізнав кут після запуску
    private var cornerGuess: RoomMatch.Place? = null
    private val looks = LinkedHashMap<String, CornerLook>()  // кути, які бачили щойно: за ними видно розмір кімнати
    private var toldStretch = false

    // магнітне ласо: приціл рухає головний потік, край шукає worker
    private var lasso: Lasso? = null
    private var lassoOn = true
    private var lassoEdges = listOf<Edge>()                  // лінії, які вже вирівнялись
    private var risen = listOf<Edge>()
    private val magnet = Magnet()
    @Volatile private var lassoAim: Vec? = null              // місце на підлозі під прицілом
    @Volatile private var lassoHint: Pair<Vec, Vec>? = null
    @Volatile private var lassoFresh = false
    private val growWalls = Runnable { raiseWalls() }
    private var lassoPending = false                         // палець торкнувся, першої точки ще нема
    private var wasClosed = false
    private var lassoDown = false
    private var lassoTurn = 0                                // лише потік worker

    /** Покрокове розтягування карти: які кути ще треба показати. */
    private class Tour(val all: List<String>) {
        val looks = LinkedHashMap<String, CornerLook>()
        val shots = HashMap<String, Pair<CornerShot, DoubleArray>>()     // кути, позначені людиною: нове фото
        val skipped = HashSet<String>()
        var startMs = 0L
        var wantMs = 0L                                                  // відколи шукаємо теперішній кут
        val left get() = all.filter { it !in looks && it !in skipped }
    }
    private var tour: Tour? = null
    @Volatile private var tourLeft: Set<String>? = null                  // для потоку worker; null - не розтягуємо
    private lateinit var tourPicture: ImageView
    private var tourShown = ""

    // чищення сітки; знімки - щоб можна було повернути
    private val cleaning = AtomicBoolean(false)
    private val before = ArrayDeque<ByteArray>()             // лише потік worker
    private var probeCount = 0

    // лінії кімнати й підгонка сітки під відео
    private val watch = LineWatch()                          // лише потік worker
    private var watchFrame: MapFrame? = null
    private var watchTurn = 0
    @Volatile private var adapt = true
    @Volatile private var adapting = false
    @Volatile private var linesNow = listOf<Edge>()
    @Volatile private var fresh = mapOf<Edge, Int>()         // щойно намальовані: скільки разів ще уточнити
    @Volatile private var freshUntil = 0L
    @Volatile private var fitWanted = Fit()
    private var fitShown = Fit()                             // лише потік GL
    private var fitMs = 0L
    @Volatile private var depthShot: DepthShot? = null
    private lateinit var linesButton: View
    private var scanEye: Vec? = null
    private var scanTurn = 0.0
    private var lastFacesMs = 0L
    private val meshing = AtomicBoolean(false)
    @Volatile private var gridLoose = false                  // міток не було: стара сітка вже не прив'язана до кімнати
    private var looseBefore = false
    @Volatile private var meshPauseMs = 1000L
    @Volatile private var gridFits = false                   // положення на карті відоме, сітка стане на місце
    @Volatile private var frameOfMap = tracker.frame
    @Volatile private var mapToWorld = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    /** Погляд на 3D-кімнату збоку: поворот, нахил, відстань. null - звичайне відео. */
    private class Orbit(val turn: Double, val lift: Double, val far: Double)
    @Volatile private var orbit: Orbit? = null

    // фото точки: наступний кадр віддаємо сюди
    @Volatile private var photoWanted: ((Bitmap) -> Unit)? = null

    // голос
    private lateinit var voice: Voice
    private var tripTitle = ""
    private var talkUntil = 0L                            // доки відповідає на запитання без імені
    private var lastAnswer = ""
    private val dice = java.util.Random()
    private var naming = false                            // чекаємо назву точки
    private var namingUntil = 0L
    private var question: (() -> Unit)? = null            // що зробити після «так»
    private var questionUntil = 0L
    private var heardLabel: TextView? = null
    private var modelButton: TextView? = null
    private var levelBar: ProgressBar? = null
    private var engineButton: TextView? = null
    private var voiceKind: TextView? = null

    @Volatile private var session: Session? = null
    private var installAsked = false
    private var cameraAsked = false
    @Volatile private var running = false
    @Volatile private var glReady = false
    private var openCvReady = false
    private var lens: WideCamera.Lens? = null             // null - основна камера з ARCore

    // потік GL
    private val picture = CameraPicture()
    private val gridPicture = GridPicture()
    private var viewWidth = 1
    private var viewHeight = 1
    @Volatile private var displayChanged = true
    private var lastDetectMs = 0L
    private var lastDepthMs = 0L
    private var lastFloorMs = 0L
    @Volatile private var floorWorldY = Double.NaN

    // важкі розрахунки йдуть у своєму потоці, щоб відео не смикалось
    private val worker = Executors.newSingleThreadExecutor()
    private val detecting = AtomicBoolean(false)
    private val measuring = AtomicBoolean(false)
    private val finder by lazy { MarkerFinder() }
    @Volatile private var markerSide = 0.15
    private val framePosted = AtomicBoolean(false)

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) status.text = "Без дозволу на камеру нічого не вийде. Дай його: ⚙️ → Дозволи"
    }
    private val askMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listenNow() else toast("Без дозволу на мікрофон робот не чутиме команд")
    }
    private val askStorage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { showMaps() }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) useFolder(uri) }
    private val pickMap = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) importMap(uri) }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            displayChanged = true
            if (lens != null) wideView.post { wide.fit() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        openCvReady = OpenCVLoader.initLocal()               // раніше за все: фото кутів читає він
        store = MapStore(this)
        store.load(tracker)
        store.loadPilot(pilot)
        markerSide = store.markerMm / 1000.0
        startMap()
        pace.driveFps = parkPrefs.getInt("driveFps", 30)
        pace.parkPerMinute = parkPrefs.getInt("parkFrames", 120)
        clockwise = parkPrefs.getBoolean("clockwise", true)
        laps = parkPrefs.getInt("laps", 1)
        voice = Voice(this)
        voice.onText = { onHeard(it) }
        voice.onStop = { onVoiceStop() }
        voice.onPartial = { s ->
            val words = Commands.clean(s.replace("[unk]", ""))
            heardLabel?.text = if (words.isEmpty()) "Чую голос, але таких слів нема в списку команд" else "Чую: $words"
        }
        voice.onLevel = { levelBar?.progress = (it * 100).toInt() }
        voice.onState = { s ->
            say(s)
            heardLabel?.text = if (s == "Слухаю") "Слухаю. Скажи: «${voice.name}, привіт»" else s
            if (voice.hasModel) modelButton?.text = "⬇️ Завантажити модель Vosk заново"
            showToggles()
        }
        buildScreen()
        loadPark()
        gridAlpha = parkPrefs.getInt("gridAlpha", 60) / 100f
        gridOnVideo = parkPrefs.getBoolean("grid", false)
        overlay.probe = parkPrefs.getInt("probe", 0)
        adapt = parkPrefs.getBoolean("adapt", true)
        loadGrid()
        refreshRoute()
        showToggles()
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, null)
    }

    /** Карту щойно відкрито: де ми на ній, ще невідомо. Без міток місце знайде сама сітка кімнати. */
    private fun startMap() {
        val byRoom = store.grid.isFile && store.grid.length() > 0 && parkPrefs.getBoolean("depth", true) || tracker.corners.isNotEmpty() ||
            parkPrefs.getBoolean("walls", false) && tracker.edges.any { !it.upright }
        tracker.startSession(byRoom)
        gridLoose = tracker.markers.isEmpty() && !byRoom
        misfit = false
        anchors = emptyList()
        looks.clear()
        endTour()
        dropLasso()
        loadCorners()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ==================== Вигляд екрана ====================

    private fun buildScreen() {
        val root = FrameLayout(this)
        surface = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setRenderer(this@RoomActivity)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY  // кадри просить nextFrame()
        }
        wideView = TextureView(this).apply { visibility = View.GONE }
        wide = WideCamera(this, wideView) { toast(it) }
        overlay = RoomOverlay(this)
        overlay.buttons = dp(68 + 54 + 10)                   // дві смуги кнопок унизу
        overlay.onFloor = { onFloorTouched(it) }
        overlay.onPark = { savePark() }
        overlay.onLine = { onLineDrawn(it) }
        overlay.onLasso = { onLasso(it) }
        overlay.onTouched = { eraseLine(it) }
        overlay.onOrbit = { turn, lift, zoom -> moveOrbit(turn, lift, zoom) }
        map = RoomMapView(this)
        map.onEdited = { loopChanged() }
        map.onLine = { onLineDrawn(it) }
        map.onTouched = { eraseLine(it) }
        map.onPick = { pick(it) }
        overlay.onPick = { pick(it) }
        overlay.onLoopMoved = { loopChanged() }
        map.setOnClickListener {
            mapBig = !mapBig
            placeMap()
        }
        status = label(13f)
        guide = label(18f).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        confirm = icon("👌", "Зрозумів", STOP) { alarms.confirm() }.apply { visibility = View.GONE }

        val match = FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        root.addView(surface, FrameLayout.LayoutParams(match, match))
        root.addView(wideView, FrameLayout.LayoutParams(match, match))
        root.addView(overlay, FrameLayout.LayoutParams(match, match))
        root.addView(map)
        tourPicture = ImageView(this).apply {
            adjustViewBounds = true
            visibility = View.GONE
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        root.addView(tourPicture, FrameLayout.LayoutParams(dp(92), wrap, Gravity.START or Gravity.TOP).apply { setMargins(dp(6), dp(130), 0, 0) })
        linesButton = icon("✏️", "Лінії") { editLines() }
        root.addView(linesButton, FrameLayout.LayoutParams(dp(64), dp(50), Gravity.END or Gravity.TOP).apply { setMargins(0, dp(100 + 120 + 4), dp(6), 0) })
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        top.addView(status, LinearLayout.LayoutParams(match, wrap))
        top.addView(confirm, LinearLayout.LayoutParams(dp(120), dp(64)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
        root.addView(top, FrameLayout.LayoutParams(match, wrap, Gravity.TOP))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottom.addView(guide, LinearLayout.LayoutParams(match, wrap))
        editBar = row()
        editBar.visibility = View.GONE
        bottom.addView(editBar, LinearLayout.LayoutParams(match, wrap))

        val big = row()
        foot = icon("👣", "Нога", OFF, 30f) { tapFoot() }
        foot.setOnLongClickListener {
            if (Board.motors) askMotors(false)               // аварійно: без запитань
            true
        }
        add(big, foot, 68, 1f)
        add(big, icon("▶️", "Їхати", ON, 30f) { askDrive() }, 68, 1f)
        val stop = icon("🛑", "СТОП", STOP, 34f) { stopDriving("Зупинено") }
        stop.setOnLongClickListener {
            releaseRobot()
            true
        }
        add(big, stop, 68, 1.6f)
        bottom.addView(big, LinearLayout.LayoutParams(match, wrap))

        val small = row()
        mainBar = small
        loopButton = icon("🔲", "Периметр") { toggleLoopEditor() }
        parkButton = icon("🚧", "Парктронік") { showPark() }
        voiceButton = icon("🎤", "Голос") { showVoice() }
        cameraButton = icon("📷", "Камера") { chooseCamera() }
        add(small, icon("📍", "+ Точка") { askNewPoint() })
        add(small, loopButton)
        add(small, icon("🗺️", "Карти") { openMaps() })
        gridButton = icon("🕸️", "Сітка") { showGrid() }
        add(small, gridButton)
        add(small, parkButton)
        add(small, voiceButton)
        add(small, cameraButton)
        add(small, icon("⚙️", "Меню") { showMenu() })
        bottom.addView(small, LinearLayout.LayoutParams(match, wrap))
        root.addView(bottom, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))
        setContentView(root)
        placeMap()
        status.text = "Запускаю камеру..."
    }

    private fun row() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0x80000000.toInt())
        setPadding(dp(1), dp(1), dp(1), dp(1))
    }

    private fun add(row: LinearLayout, v: View, height: Int = 54, weight: Float = 1f) =
        row.addView(v, LinearLayout.LayoutParams(0, dp(height), weight).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) })

    /** Кнопка: велика іконка і дрібний підпис під нею. */
    private fun icon(picture: String, title: String, color: Int = OFF, size: Float = 22f, action: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = title
            paint(this, color)
            addView(TextView(context).apply {
                text = picture
                textSize = size
                gravity = Gravity.CENTER
                includeFontPadding = false
            })
            addView(TextView(context).apply {
                text = title
                textSize = 8f
                maxLines = 1
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(0xFFFFFFFF.toInt())
            })
            setOnClickListener { action() }
        }

    private fun paint(v: View, color: Int) {
        v.background = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(8).toFloat()
        }
    }

    private fun showToggles() {
        paint(loopButton, if (overlay.edit == Edit.LOOP) PICKED else OFF)
        paint(parkButton, if (parkOn) ON else OFF)
        paint(voiceButton, if (voice.listening) (if (voice.locked) PICKED else ON) else OFF)
        paint(gridButton, if (scanning) STOP else if (orbit != null) PICKED else if (gridOnVideo) ON else OFF)
        paint(cameraButton, if (lens != null) PICKED else OFF)
    }

    private fun label(size: Float) = TextView(this).apply {
        textSize = size
        setTextColor(0xFFFFFFFF.toInt())
        setBackgroundColor(0xB0000000.toInt())
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    private fun placeMap() {
        val m = resources.displayMetrics
        val wide = if (mapBig) m.widthPixels * 96 / 100 else dp(120)
        val high = if (mapBig) minOf(m.heightPixels * 60 / 100, m.heightPixels - dp(68 + 54 + 80)) else dp(120)
        map.layoutParams = FrameLayout.LayoutParams(wide, high, if (mapBig) Gravity.CENTER else Gravity.END or Gravity.TOP)
            .apply { if (!mapBig) setMargins(0, dp(100), dp(6), 0) else bottomMargin = dp(60) }
        showLinesButton()
    }

    private fun showLinesButton() {
        // лежачи телефон низький: кнопка стає ліворуч від карти, а не під нею
        val low = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        linesButton.layoutParams = (linesButton.layoutParams as FrameLayout.LayoutParams).apply {
            setMargins(0, dp(if (low) 100 else 100 + 120 + 4), dp(if (low) 6 + 120 + 4 else 6), 0)
        }
        linesButton.visibility = if (!mapBig && lens == null && !scanning && overlay.edit == Edit.NONE) View.VISIBLE else View.GONE
    }

    // ==================== Мотори і СТОП ====================

    private fun tapFoot() {
        if (!Board.motors) {
            askMotors(true)
            return
        }
        AlertDialog.Builder(this).setTitle("Вимкнути мотори?")
            .setMessage("Робот перестане тримати баланс і впаде. Притримай його рукою.\n\nАварійно, без запитання: довге натискання на 👣.")
            .setPositiveButton("Вимкнути") { _, _ -> askMotors(false) }
            .setNegativeButton("Ні", null).show()
    }

    private fun askMotors(on: Boolean) {
        val send = Board.send
        if (send == null || !Board.online) {
            toast("Плата не підключена. Повернись на головний екран і підключи її")
            return
        }
        if (!on) {
            driver.release()
            Board.release()
            alarms.userMotorsOff()
        }
        Board.notice = ""
        send("F:${if (on) 1 else 0}\n")
    }

    private fun showMotors() {
        val on = Board.online && Board.motors                // показуємо стан плати, а не бажання
        if (footShown == on) return
        footShown = on
        paint(foot, if (on) ON else OFF)
    }

    /** Зупинитись і стояти. Повторні натискання нічого не псують. */
    private fun stopDriving(why: String) {
        val was = pilot.active
        Board.drive(driver.stop(why))                        // нульова команда готова відразу
        drive()
        if (was) finishTrip(why)
        say(why)
    }

    private fun releaseRobot() {
        driver.release()
        Board.release()
        say("Автопілот вимкнено, баланс тримає материнка")
    }

    /** Чому зараз їхати не можна; null - можна. */
    private fun whyNotDrive(): String? = when {
        lens != null -> "Місце рахує лише стандартна камера. Перемкни 📷"
        !Board.online -> "Плата не підключена. Повернись на головний екран і підключи її"
        Board.mode != Board.MODE_STICKS -> "На головному екрані вибери режим «1 гіроплата + стіки»"
        !Board.motors -> "Постав робота рівно і торкнись кнопки 👣 Нога"
        !Board.wheelsKnown -> "Плата ще не знає напрямку коліс. Поїздь стіком прямо вперед-назад кілька разів"
        !running || !tracker.located -> "Спершу телефон має зрозуміти, де він. Дивись підказку зверху"
        !pilot.learned -> "Спершу робот має вивчити свій рух: торкнись ▶️ Їхати"
        else -> null
    }

    // ==================== Їзда ====================

    private fun askDrive() {
        val why = whyNotDrive()
        if (why != null && (pilot.learned || !why.contains("вивчити"))) {
            toast(why)
            return
        }
        if (!pilot.learned) {
            AlertDialog.Builder(this).setTitle("Спершу вивчу рух")
                .setMessage("Робот трохи повернеться на місці, потім проїде до пів метра вперед або назад. Так телефон дізнається, де в робота перед.\n\nЗвільни метр навколо і стій поруч. Зупинити: торкнись екрана будь-де.")
                .setPositiveButton("Почати") { _, _ -> start("вивчення руху", false) { pilot.learn(it) } }
                .setNegativeButton("Не зараз", null).show()
            return
        }
        val items = ArrayList<Pair<String, () -> Unit>>()
        lastTask?.let { task -> items += "⏯ Продовжити" to { start("продовження", true, task) } }
        items += "⬆️ 1 метр прямо" to { driveMeter() }
        if (overlay.route != null) items += "🔲 Периметр ${if (clockwise) "за годинником" else "проти годинника"}, кіл: ${lapsText()}" to { driveLoop(clockwise, laps) }
        for (p in tracker.points) {
            items += String.format(Locale.US, "📍 %s  (%.1f м)", p.name, tracker.position.floorDistance(p.pos)) to { driveTo(p) }
        }
        choose("Куди їхати?", items.map { it.first }) { items[it].second() }
    }

    private fun driveMeter() {
        val goal = tracker.position + Vec(sin(tracker.heading), 0.0, cos(tracker.heading))
        target = null
        start("1 метр прямо", true) { pilot.driveTo(goal, it) }
    }

    private fun driveTo(p: MapPoint) = surely {
        target = p
        start("до точки ${p.name}", true) { pilot.driveTo(p.pos, it) }
    }

    /** Видиме не схоже на карту: везти робота за такою картою можна лише свідомо. */
    private fun surely(go: () -> Unit) {
        if (!misfit) go()
        else AlertDialog.Builder(this).setTitle("⚠️ Місце може бути хибне")
            .setMessage("Те, що я бачу, не схоже на карту. Робот може поїхати не туди. Краще спершу поводь камерою по стінах.")
            .setPositiveButton("Не їхати", null).setNegativeButton("Їхати все одно") { _, _ -> go() }.show()
    }

    private fun driveLoop(clockwise: Boolean, laps: Int): Boolean {
        if (Loop.crosses(tracker.loop)) {
            toast("Лінія периметра перетинає сама себе. Виправ кути")
            return false
        }
        val loop = Loop.of(tracker.loop, clockwise)
        if (loop == null) {
            toast("Намалюй периметр: щонайменше 3 кути")
            return false
        }
        overlay.route = loop
        map.route = loop
        target = null
        surely { start("периметр", true) { pilot.follow(loop, laps, it) } }
        return true
    }

    private fun start(title: String, remember: Boolean, task: (Long) -> Unit) {
        whyNotDrive()?.takeIf { pilot.learned || !it.contains("вивчити") }?.let {
            toast(it)
            return
        }
        closeEditor()
        if (remember) lastTask = task
        beeped = 0
        Board.notice = ""
        val now = SystemClock.elapsedRealtime()
        trip.start(now, title)
        tripTitle = title
        driver.start { task(now) }
    }

    private fun finishTrip(message: String) {
        store.savePilot(pilot)
        if (trip.empty) return
        countTrip(message)
        val text = trip.finish(message)
        val name = trip.fileName()
        worker.execute {
            try {
                store.writeFile(name, text)
            } catch (_: IOException) {
                // журнал - не причина зупиняти роботу
            }
        }
    }

    /** 10 разів на секунду: що робити роботу просто зараз. */
    private fun drive() {
        showMotors()
        val now = SystemClock.elapsedRealtime()
        watchPark(now)
        watchAlarms(now)

        val was = pilot.mode
        val problem = when {
            !pilot.active || was == Pilot.Mode.COUNTDOWN -> null
            !Board.autoAnswers -> "Плата не відповідає автопілоту. Чи прошита нова прошивка?"
            else -> Board.autoProblem()
        }
        val order = driver.tick(now, running && Board.online, Board.motors, problem)
        if (order == null) Board.release() else Board.drive(order)
        if (order != null && pilot.active && was != Pilot.Mode.COUNTDOWN) {
            trip.add(now, pilot, tracker.position, tracker.heading, order, obstacle)
        }
        if (pilot.mode == Pilot.Mode.COUNTDOWN) {
            val left = pilot.secondsToStart(now)
            if (left != beeped) {
                beeped = left
                beeper.countdown()
            }
        } else if (was == Pilot.Mode.COUNTDOWN && pilot.active) {
            beeper.go()
        }
        if (was != Pilot.Mode.IDLE && !pilot.active && pilot.message.isNotEmpty()) {       // щойно закінчили самі
            say(pilot.message)
            if (pilot.arrived) beeper.done() else beeper.failed()
            voice.say(if (pilot.arrived && pilot.message == "На місці") "Приїхав." else pilot.message.removePrefix("Стоп: ").removePrefix("Стоп. "))
            finishTrip(pilot.message)
        }
    }

    private fun driveText(now: Long): String? = when {
        !pilot.active -> null
        pilot.mode == Pilot.Mode.COUNTDOWN -> "Рушаю через ${pilot.secondsToStart(now)}. Дотик до екрана - стоп"
        pilot.blocked -> "Чекаю: попереду перешкода. Дотик до екрана - стоп"
        pilot.mode == Pilot.Mode.LOOP -> String.format(Locale.US, "Периметр, коло %d, %.1f км/год. Дотик - стоп", pilot.lapsDone + 1, abs(Board.speedKmh))
        pilot.learned -> String.format(Locale.US, "Їду, %.1f км/год. Дотик до екрана - стоп", abs(Board.speedKmh))
        else -> "Вивчаю рух. Дотик до екрана - стоп"
    }

    /** Поки робот їде сам, дотик будь-куди - це стоп, і більше нічого. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        pace.wake(SystemClock.elapsedRealtime())
        if (event.actionMasked == MotionEvent.ACTION_DOWN && pilot.active) {
            stopDriving("Зупинено дотиком")
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay.post {                                        // коли екран уже повернувся
            placeMap()
            showParkLines()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && !pilot.active && overlay.edit != Edit.NONE) {
            closeEditor()                                     // «назад» спершу закриває редагування
            return true
        }
        if (pilot.active && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            stopDriving("Зупинено кнопкою")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ==================== Частота кадрів ====================

    /** Просить черговий кадр; повертає, через скільки мілісекунд спитати знову. */
    private fun nextFrame(): Long {
        val now = SystemClock.elapsedRealtime()
        if (scanning || overlay.edit != Edit.NONE) pace.wake(now)
        val state = pace.state(now, pilot.active)
        parked = state == Pace.State.PARK
        frameMs = pace.frameMs(state)
        if (!running) return 100
        if (now - drawnMs >= frameMs - 3) {
            drawnMs = now
            posedMs = now
            surface.requestRender()
        } else if (now - posedMs >= pace.poseMs(state) - 3) {
            posedMs = now
            surface.queueEvent { if (glReady) look(false) }   // картинка та сама, а місце вже нове
        }
        // прокидаємось часто, щоб дотик чи старт не чекали цілу секунду
        return (minOf(drawnMs + frameMs, posedMs + pace.poseMs(state)) - now).coerceIn(5L, 33L)
    }

    private fun askFrames() {
        val box = panel()
        slider(box, "🏎️ Під час їзди, кадрів за секунду", 1, 30, pace.driveFps, "") {
            pace.driveFps = it
            parkPrefs.edit().putInt("driveFps", it).apply()
        }
        slider(box, "🅿️ На стоянці, кадрів за хвилину", 60, 200, pace.parkPerMinute, "") {
            pace.parkPerMinute = it
            parkPrefs.edit().putInt("parkFrames", it).apply()
        }
        box.addView(small("Менше кадрів - холодніший телефон і довша батарея.\n\nНа їзду це не впливає: своє місце робот рахує щонайменше 14 разів на секунду, навіть коли відео показує 1 кадр.\n\nСтоянка починається, коли 10 секунд ніхто не їде, не рухає телефон і не торкається екрана. Торкнись - і відео знову плавне."))
        AlertDialog.Builder(this).setTitle("🎞️ Частота кадрів").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Готово", null).show()
    }

    // ==================== Звукові коди ====================

    private fun watchAlarms(now: Long) {
        val before = alarms.current
        val code = alarms.tick(
            now, System.currentTimeMillis(),
            Alarms.State(Board.online, Board.motors, lens != null || now - trackedMs < maxOf(400, frameMs * 2), pilot.blocked, Board.leanDeg)
        )
        if (code != null) {
            beeper.code(code.beeps)
            if (code != before) voice.say("Увага: ${code.text}.")
        }
        confirm.visibility = if (alarms.needsConfirm) View.VISIBLE else View.GONE
    }

    private fun showLog() {
        val format = SimpleDateFormat("HH:mm:ss", Locale.US)
        val text = if (alarms.log.isEmpty()) "Попереджень не було."
        else alarms.log.joinToString("\n") { "${format.format(Date(it.ms))}  ${it.code.beeps} пік: ${it.code.text}" }
        AlertDialog.Builder(this).setTitle("Звукові попередження")
            .setMessage(
                "$text\n\nЩо означають сигнали:\n2 - сильний нахил або перешкода\n3 - загубив місце\n4 - зник зв'язок із платою\n5 - мотори вимкнулись самі\n\n4 і 5 звучать, доки не торкнешся «Зрозумів»."
            )
            .setPositiveButton("Добре", null)
            .setNeutralButton("Послухати") { _, _ ->
                for (i in 2..5) ticker.postDelayed({ beeper.code(i) }, (i - 2) * 2200L)
            }.show()
    }

    // ==================== Парктронік ====================

    private fun parkKey() = (if (lens == null) "main" else "wide") +
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "_land" else "_port"

    private fun loadPark() {
        parkOn = parkPrefs.getBoolean("on", false)
        parkBrake = parkPrefs.getBoolean("brake", true)
        overlay.symmetric = parkPrefs.getBoolean("symmetric", true)
        overlay.redCm = parkPrefs.getInt("red", 40)
        overlay.yellowCm = parkPrefs.getInt("yellow", 100)
        rule.redM = overlay.redCm / 100.0
        rule.yellowM = overlay.yellowCm / 100.0
        obstacles.halfWidth = parkPrefs.getInt("width", 60) / 200.0
        showParkLines()
    }

    private fun showParkLines() {
        val saved = parkPrefs.getString("spots_" + parkKey(), null)?.split(";")?.mapNotNull { it.toFloatOrNull() }
        overlay.park = if (!parkOn) null else if (saved != null && saved.size == 9) ParkLines(
            Spot(saved[0], saved[1]), Spot(saved[2], saved[3]), Spot(saved[4], saved[5]), Spot(saved[6], saved[7]),
            saved[8].toDouble().takeIf { it > -9 }
        ) else ParkLines.typical(overlay.lowest)
        overlay.invalidate()
    }

    private fun savePark() {
        val p = overlay.park ?: return
        val all = p.spots.flatMap { listOf(it.x, it.y) } + (p.pitch ?: -10.0).toFloat()
        parkPrefs.edit().putString("spots_" + parkKey(), all.joinToString(";")).apply()
    }

    private fun setPark(on: Boolean) {
        parkOn = on
        parkPrefs.edit().putBoolean("on", on).apply()
        obstacle = null
        obstacles.reset()
        showParkLines()
        showToggles()
    }

    private fun watchPark(now: Long) {
        val seenNow = if (parkOn && lens == null && now - obstacleMs < 1500) obstacle else null
        val k = rule.clearance(seenNow)
        overlay.zone = if (!parkOn || seenNow == null) 0 else if (k == 0.0) 2 else if (k < 1) 1 else 0
        pilot.clearance = if (parkOn && parkBrake) k else 1.0
        // низький писк, як у машині: що ближче, то частіше; на місці мовчимо
        if (overlay.zone > 0 && pilot.active && pilot.mode != Pilot.Mode.COUNTDOWN && seenNow != null && !pilot.blocked) {
            val every = (200 + 600 * (seenNow / rule.yellowM)).toLong()
            if (now - parkBeepMs > every) {
                parkBeepMs = now
                beeper.park()
            }
        }
    }

    private fun showPark() {
        if (overlay.edit == Edit.PARK) {
            closeEditor()
            return
        }
        val box = panel()
        box.addView(check("Показувати смужки", parkOn) { setPark(it) })
        box.addView(check("Зупинятись перед перешкодою", parkBrake) {
            parkBrake = it
            parkPrefs.edit().putBoolean("brake", it).apply()
        })
        box.addView(check("Симетрично: тягну один бік, другий повторює", overlay.symmetric) {
            overlay.symmetric = it
            parkPrefs.edit().putBoolean("symmetric", it).apply()
        })
        val red = number(box, "Червона смужка, см: тут робот зупиниться", overlay.redCm)
        val yellow = number(box, "Жовта смужка, см: звідси їде повільніше", overlay.yellowCm)
        val width = number(box, "Ширина робота із запасом, см", (obstacles.halfWidth * 200).toInt())
        box.addView(small(
            if (lens != null) "Перешкоди шукає лише стандартна камера. Тут смужки - просто розмітка."
            else if (hasDepth) "Перешкоди шукає камера. Вона може не побачити голу стіну, скло й темне, тож це підказка, а не захист."
            else "Цей телефон не міряє відстань камерою, тож смужки - лише розмітка для ока."
        ))
        fun keep(): Boolean {
            val r = red.text.toString().toIntOrNull()
            val y = yellow.text.toString().toIntOrNull()
            val w = width.text.toString().toIntOrNull()
            if (r == null || y == null || w == null || r !in 20..200 || y !in r + 10..300 || w !in 30..120) {
                toast("Червона 20-200 см, жовта далі за червону хоча б на 10 см, ширина 30-120 см")
                return false
            }
            parkPrefs.edit().putInt("red", r).putInt("yellow", y).putInt("width", w).apply()
            loadPark()
            return true
        }
        AlertDialog.Builder(this).setTitle("🚧 Парктронік").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Зберегти") { _, _ -> keep() }
            .setNeutralButton("Тягнути точки") { _, _ -> if (keep()) editPark() }
            .setNegativeButton("Закрити", null).show()
    }

    private fun editPark() {
        if (scanning) {
            toast("Спершу закінчи сканування: ✅")
            return
        }
        orbit = null
        setPark(true)
        overlay.edit = Edit.PARK
        editBar.removeAllViews()
        add(editBar, icon("🪄", "Поставити самі") { autoPark() })
        add(editBar, icon("↩️", "Типові") {
            overlay.park = ParkLines.typical(overlay.lowest)
            savePark()
            overlay.invalidate()
        })
        add(editBar, icon("✅", "Готово", ON) { closeEditor() })
        showBar(true)
        say("Тягни 4 кружки: нижні - на ${overlay.redCm} см, верхні - на ${overlay.yellowCm} см від робота")
        showToggles()
    }

    /** Ставить точки за розрахунком: де на підлозі 40 і 100 см та ширина робота. */
    private fun autoPark() {
        val spots = overlay.floorSpots(obstacles.halfWidth, rule.redM, rule.yellowM)
        if (spots == null) {
            toast("Ще не бачу підлоги. Повільно поводи камерою по підлозі")
            return
        }
        overlay.park = spots
        savePark()
        overlay.invalidate()
    }

    // ==================== Периметр ====================

    private fun lapsText() = if (laps == 0) "без зупинки" else "$laps"

    private fun refreshRoute() {
        if (Loop.crosses(tracker.loop)) {                    // точки ставлять у будь-якому порядку
            val clean = Loop.untangle(tracker.loop)
            tracker.loop.clear()
            tracker.loop += clean
        }
        val r = if (tracker.loop.size >= 3 && !Loop.crosses(tracker.loop)) Loop.of(tracker.loop, clockwise) else null
        overlay.route = r
        map.route = r
        overlay.invalidate()
        map.invalidate()
    }

    private fun pick(p: Vec?) {
        map.picked = p
        overlay.picked = p
    }

    /** Периметр за сіткою: обійти вільну підлогу, не ближче заданого до стін і меблів. */
    private fun autoLoop() {
        if (mesh == null) {
            toast("Спершу відскануй кімнату: 🕸️. Периметр складаю за сіткою")
            return
        }
        val all = listOf(35, 40, 50, 60, 80)
        choose("Відстань від середини робота до стін і меблів", all.map { "$it см" + if (it == 50) " (звичайно)" else if (it < 40) ": впритул" else "" }) { i ->
            val floorAt = tracker.floorY
            worker.execute {
                val m = mesh
                val floor = m?.floorY ?: floorAt
                val line = if (m == null || floor == null) null else Outline.of(scan.obstacles(), m.edges, floor, all[i] / 100.0)
                runOnUiThread {
                    if (line == null) toast("Вільної підлоги замало. Вибери меншу відстань або доскануй підлогу")
                    else {
                        tracker.loop.clear()
                        tracker.loop += line
                        pick(null)
                        loopChanged()
                    }
                }
            }
        }
    }

    private fun loopChanged() {
        refreshRoute()
        store.save(tracker)
        val n = tracker.loop.size
        say(
            when {
                n < 3 -> "Кутів: $n. Треба щонайменше 3"
                Loop.crosses(tracker.loop) -> "Лінія перетинає сама себе. Прибери зайвий кут"
                else -> String.format(Locale.US, "Периметр %.1f м, кутів: %d", overlay.route?.length ?: 0.0, n)
            }
        )
    }

    private fun toggleLoopEditor() {
        if (overlay.edit == Edit.LOOP) {
            closeEditor()
            return
        }
        if (lens != null) {
            toast("Периметр малюється зі стандартною камерою. Перемкни 📷")
            return
        }
        if (scanning) {
            toast("Спершу закінчи сканування: ✅")
            return
        }
        if (!ready()) return
        overlay.edit = Edit.LOOP
        map.editing = true
        showLoopBar()
        say(
            if (tracker.floorY == null) "Повільно поводи камерою по підлозі, щоб я її побачив"
            else "Торкнись підлоги - новий кут. Кут можна тягнути. 🪄 складе периметр сам"
        )
        showToggles()
    }

    private fun showLoopBar() {
        editBar.removeAllViews()
        add(editBar, icon("📌", "Кут тут") {
            val p = tracker.position.let { Vec(it.x, tracker.floorY ?: it.y, it.z) }
            tracker.loop.add(Loop.place(tracker.loop, p), p)
            pick(p)
            loopChanged()
        })
        add(editBar, icon("↩️", "Прибрати") {
            val i = tracker.loop.indexOf(map.picked)
            if (i >= 0) tracker.loop.removeAt(i) else if (tracker.loop.isNotEmpty()) tracker.loop.removeAt(tracker.loop.size - 1)
            pick(null)
            loopChanged()
        })
        add(editBar, icon("🗑️", "Стерти") {
            tracker.loop.clear()
            pick(null)
            loopChanged()
        })
        add(editBar, icon("🪄", "Сам") { autoLoop() })
        add(editBar, icon("🔍", "На карті") {
            mapBig = !mapBig
            placeMap()
        })
        add(editBar, icon(if (clockwise) "↻" else "↺", if (clockwise) "За годин." else "Проти год.", PICKED) {
            clockwise = !clockwise
            parkPrefs.edit().putBoolean("clockwise", clockwise).apply()
            refreshRoute()
            showLoopBar()
        })
        add(editBar, icon("🔁", "Кіл: ${if (laps == 0) "∞" else "$laps"}", PICKED) {
            val all = listOf(1, 2, 3, 5, 10, 0)
            choose("Скільки кіл?", all.map { if (it == 0) "Без зупинки" else "$it" }) {
                laps = all[it]
                parkPrefs.edit().putInt("laps", laps).apply()
                showLoopBar()
            }
        })
        add(editBar, icon("✅", "Готово") { closeEditor() })
        showBar(true)
    }

    private fun onFloorTouched(touched: List<Vec>) {
        if (touched.isEmpty()) {
            toast(if (tracker.floorY == null) "Ще не бачу підлоги. Повільно поводи камерою по підлозі" else "Тут не підлога або надто далеко")
            return
        }
        val length = touched.zipWithNext { a, b -> a.floorDistance(b) }.sum()
        val new = if (length < 0.25) listOf(touched.last())  // торкнулись - один кут
        else Loop.simplify(touched)                          // провели пальцем - ціла лінія
        tracker.loop.addAll(Loop.place(tracker.loop, new.first()), new)
        pick(new.last())
        loopChanged()
    }

    /** Кнопки редагування стають на місце звичайних, щоб відео не зменшувалось. */
    private fun showBar(edit: Boolean) {
        showLinesButton()
        editBar.visibility = if (edit) View.VISIBLE else View.GONE
        mainBar.visibility = if (edit) View.GONE else View.VISIBLE
    }

    private fun closeEditor() {
        if (scanning) return                                 // сканування закінчує лише своя кнопка
        overlay.edit = Edit.NONE
        orbit = null
        map.editing = false
        map.lines = false
        showBar(false)
        if (mapBig) {
            mapBig = false
            placeMap()
        }
        showToggles()
    }

    // ==================== 3D-сітка кімнати ====================

    private fun loadGrid() {
        val file = store.grid
        val shape = shapeOf()
        fresh = emptyMap()
        worker.execute {
            watch.reset()
            fitWanted = Fit()
            before.clear()
            scan.clear()
            shape()
            scan.resize(parkPrefs.getInt("gridMm", 50) / 1000.0)
            try {
                if (file.isFile) scan.read(file.inputStream())
            } catch (_: IOException) {
                // нема сітки - нічого й показувати
            }
            publishMesh()
        }
    }

    /** Лінії й рівняння, які вибрала людина; викликати в потоці worker. */
    private fun shapeOf(): () -> Unit {
        val lines = tracker.edges.toList()
        val gone = tracker.hidden.toList()
        val find = tracker.findLines
        val walls = parkPrefs.getInt("align", 0) / 100.0
        val ground = parkPrefs.getInt("floor", 0) / 100.0
        return {
            scan.setLines(lines)
            scan.hidden = gone
            scan.findLines = find
            scan.share = walls
            scan.floorShare = ground
        }
    }

    /** Лише з потоку worker. */
    private fun publishMesh() {
        // під час сканування видно все: сіре підказує, куди ще глянути
        val kinds = parkPrefs.getInt("kinds", ALL_KINDS)
        scan.only = if (scanning || kinds == ALL_KINDS) null else Scan.Kind.values().filter { kinds shr it.ordinal and 1 == 1 }.toSet()
        scan.oneWall = !scanning && parkPrefs.getBoolean("oneWall", false)
        scan.wallHigh = if (scanning || !parkPrefs.getBoolean("walls", false)) 0.0 else parkPrefs.getInt("wallHigh", 100) / 100.0
        val m = if (scan.nothing) null else scan.mesh()
        mesh = m
        if (!scanning) {
            sense.setMap(m?.raw, m?.floorY)
            val able = sense.ready
            runOnUiThread {
                misfit = false
                // надто мало стін, щоб упізнати кімнату, а міток нема: починаємо, як без карти
                if (!able && !tracker.located && tracker.markers.isEmpty() && tracker.corners.isEmpty()) {
                    tracker.startSession()
                    gridLoose = true
                }
            }
        }
        val b = m?.plan?.let { Bitmap.createBitmap(it.colors, it.w, it.h, Bitmap.Config.ARGB_8888) }
        runOnUiThread {
            scanText = if (m == null) "" else legend(m.areas)
            map.showPlan(b, m?.plan)
            refreshEdges()
        }
    }

    // ==================== Лінії кімнати ====================

    /** Які лінії зараз діють; усі краї підлоги ставимо на одну висоту, як у сітці. */
    private fun refreshEdges() {
        val m = mesh
        val floor = m?.floorY ?: tracker.floorY
        if (m?.floorY != null && !scanning && abs((tracker.floorY ?: 1e9) - m.floorY) > 0.002) {
            // висоту карти тримає підлога сітки: тоді сітка лягає точно на справжню підлогу
            tracker.floorY = m.floorY
            for (i in tracker.loop.indices) tracker.loop[i] = tracker.loop[i].let { Vec(it.x, m.floorY, it.z) }
            pick(null)
        }
        if (floor != null) for (e in tracker.edges) {
            val up = floor - e.a.y
            if (e.upright) {
                e.a = Vec(e.a.x, floor, e.a.z)
                e.b = Vec(e.b.x, maxOf(e.b.y, floor + 0.1), e.b.z)
            } else if (abs(up) > 1e-6) {
                e.a = Vec(e.a.x, floor, e.a.z)
                e.b = Vec(e.b.x, floor, e.b.z)
            }
        }
        linesNow = m?.edges ?: tracker.edges.toList()
        overlay.edges = linesNow
        map.edges = linesNow
        overlay.invalidate()
        map.invalidate()
    }

    /** Лінії змінились: перерахувати сітку з ними. */
    private fun applyLines() {
        store.save(tracker)
        val shape = shapeOf()
        refreshEdges()
        worker.execute {
            shape()
            publishMesh()
        }
    }

    private fun editLines() {
        if (lens != null) {
            toast("Лінії малюються зі стандартною камерою. Перемкни 📷")
            return
        }
        if (!ready()) return
        closeEditor()
        dropLasso()
        wasClosed = Walls.contour(tracker.edges) != null
        overlay.edit = Edit.LINES
        map.lines = true
        showLinesBar()
        say(if (tracker.floorY == null) "Повільно поводи камерою по підлозі, щоб я її побачив" else if (lassoOn) LASSO_HINT else "Веди пальцем уздовж краю підлоги. Лінія сама дотягнеться до кута")
        showToggles()
    }

    private fun showLinesBar() {
        editBar.removeAllViews()
        overlay.lasso = lassoOn
        fun tool(magnetic: Boolean, upright: Boolean) {
            lassoOn = magnetic
            overlay.drawUpright = upright
            map.upright = upright
            showLinesBar()
            say(if (magnetic) LASSO_HINT else if (upright) "Веди пальцем від підлоги вгору вздовж кута" else "Веди пальцем уздовж краю підлоги")
        }
        add(editBar, icon("🧲", "Ласо", if (lassoOn) PICKED else OFF) { tool(true, false) })
        // другий дотик міняє край підлоги на вертикальний кут
        val upright = overlay.drawUpright
        add(editBar, icon(if (upright) "↕️" else "➖", if (upright) "Вертикаль" else "Пряма", if (!lassoOn) PICKED else OFF) { tool(false, if (lassoOn) upright else !upright) })
        add(editBar, icon("🔍", "На карті") {
            mapBig = !mapBig
            placeMap()
        })
        add(editBar, icon("📸", "Фото кута") { showCorners() })
        val walls = parkPrefs.getBoolean("walls", false)
        add(editBar, icon("🏗️", "Стіни", if (walls) ON else OFF) { setWalls(!walls) })
        add(editBar, icon("↩️", "Прибрати") {
            tracker.edges.lastOrNull()?.let { tracker.edges.removeAll(arcOf(it).toSet()) }
            dropLasso()
            applyLines()
        })
        add(editBar, icon("🗑️", "Стерти") {
            eraseLines()
        })
        add(editBar, icon("✅", "Готово", ON) { closeEditor() })
        showBar(true)
    }

    /** Рівні стіни з намальованих країв підлоги: увімкнути чи вимкнути. Сам скан лишається. */
    private fun setWalls(on: Boolean) {
        parkPrefs.edit().putBoolean("walls", on).apply()
        applyLines()
        if (overlay.edit == Edit.LINES) showLinesBar()
        if (on && !gridOnVideo && !gridLoose) {
            gridOnVideo = true
            parkPrefs.edit().putBoolean("grid", true).apply()
            showToggles()
        }
        toast(
            if (!on) "Стіни з ліній вимкнено: сітка знову така, як наскановано"
            else if (tracker.edges.none { !it.upright }) "Увімкнено. Веди пальцем уздовж краю підлоги, і з лінії виросте рівна стіна"
            else if (Walls.contour(tracker.edges) != null) "🏗️ Стіни виросли. Кімнату обведено по колу, підлога заповнена ✅"
            else "🏗️ Стіни виросли. Обведи кімнату по колу, і підлога заповниться сама"
        )
    }

    // ==================== Магнітне ласо ====================

    /** Дуга складається з коротких шматочків: стираємо її всю. */
    private fun arcOf(e: Edge): List<Edge> {
        if (!e.curve) return listOf(e)
        val out = arrayListOf(e)
        var i = 0
        while (i < out.size) {
            val c = out[i++]
            for (o in tracker.edges) if (o.curve && o !in out && listOf(o.a, o.b).any { p -> p.floorDistance(c.a) < 0.02 || p.floorDistance(c.b) < 0.02 }) out += o
        }
        return out
    }

    private fun dropLasso() {
        ticker.removeCallbacks(growWalls)
        lasso = null
        lassoHint = null
        lassoEdges = emptyList()
        risen = emptyList()
        // карту відкривають і тоді, коли екрана ще нема
        if (::overlay.isInitialized) overlay.lassoTrail = emptyList()
    }

    private fun onLasso(down: Boolean) {
        if (down) {
            if (tracker.floorY == null) toast("Ще не бачу підлоги. Повільно поводи камерою по підлозі")
            lassoFresh = true
            lassoHint = null
            lassoDown = true
            lassoAim = overlay.lassoAim()
            lassoPending = true
            return
        }
        lassoDown = false
        lassoAim = null
        lassoPending = false
        if (lasso?.end() == true) straighten()
        overlay.lassoTrail = emptyList()
        overlay.invalidate()
    }

    /** Потік worker: край підлоги біля прицілу. Без чіткого краю лишається місце під самим прицілом. */
    private fun pullLasso(grey: ByteArray, lens: Lens3, aim: Vec) {
        if (lassoFresh) {
            lassoFresh = false
            magnet.reset()
        }
        if (lens.far(aim) < 0.3) return
        val hint = lassoHint?.let { (p, d) ->
            val q = p + d * 0.2
            if (lens.far(p) < 0.3 || lens.far(q) < 0.3) null else doubleArrayOf(lens.u(p), lens.v(p), kotlin.math.atan2(lens.v(q) - lens.v(p), lens.u(q) - lens.u(p)))
        }
        val reach = minOf(lens.w, lens.h) * 0.055
        val hit = magnet.pull(grey, lens.w, lens.h, lens.u(aim), lens.v(aim), reach, hint)
        val at = hit?.let { h ->
            val r = lens.ray(h.u, h.v)
            if (r.y > -0.05) null else lens.eye + r * ((aim.y - lens.eye.y) / r.y)
        }?.takeIf { it.floorDistance(aim) < 0.35 }
        runOnUiThread { if (!isFinishing) onLassoPoint(at ?: aim, at != null) }
    }

    private fun onLassoPoint(p: Vec, strong: Boolean) {
        if (!lassoDown || overlay.edit != Edit.LINES) return
        val at = overlay.fit.back(p)
        // стіни кімнати здебільшого під прямим кутом: напрямок беремо з того, що вже намальовано
        val l = lasso ?: Lasso(tracker.edges.filter { !it.upright && !it.curve && it.length > 0.7 }.maxByOrNull { it.length }?.along?.azimuth).also { lasso = it }
        if (lassoPending) {
            lassoPending = false
            l.begin(at)
        }
        val grown = l.add(at, strong, tracker.position)
        overlay.lassoTrail = l.trail.map { Vec(it.x, at.y, it.z) }
        overlay.lassoStrong = strong
        lassoHint = l.ahead()?.let { (a, d) -> overlay.fit.of(Vec(a.x, at.y, a.z)).let { q -> q to overlay.fit.of(Vec(a.x + d.x, at.y, a.z + d.z)) - q } }
        if (grown) straighten()
        overlay.invalidate()
    }

    /** Лінія дійшла до кута або пройшла метр: стає рівною, а за секунду з неї росте стіна. */
    private fun straighten() {
        val l = lasso ?: return
        val floor = tracker.floorY ?: return
        fun v(p: Vec) = Vec(p.x, floor, p.z)
        val news = l.pieces().flatMap { piece ->
            piece.path.zipWithNext { a, b ->
                val e = Edge(v(a), v(b), false, curve = piece.arc)
                val n = Vec(e.along.z, 0.0, -e.along.x)
                e.inward = if (n.dot(piece.eye - a) >= 0) n else n * -1.0
                e
            }
        }
        if (news.isEmpty()) return
        tracker.edges.removeAll(lassoEdges.toSet())
        // ту саму стіну обводили раніше: нова лінія заступає стару
        tracker.edges.removeAll { old ->
            !old.upright && news.any { n -> Edges.same(n, old) && listOf(old.a, old.b).all { Lasso.away(n.a, n.b, it) < 0.3 } }
        }
        tracker.edges += news
        lassoEdges = news
        linesNow = linesNow.filter { it.upright || !it.drawn } + tracker.edges.filter { !it.upright }
        overlay.edges = linesNow
        map.edges = linesNow
        overlay.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        ticker.removeCallbacks(growWalls)
        ticker.postDelayed(growWalls, 1000)
    }

    private fun raiseWalls() {
        val closed = Walls.contour(tracker.edges) != null
        if (!parkPrefs.getBoolean("walls", false)) parkPrefs.edit().putBoolean("walls", true).apply()
        if (!gridOnVideo && !gridLoose) {
            gridOnVideo = true
            parkPrefs.edit().putBoolean("grid", true).apply()
        }
        // піднімаються лише ті, що щойно з'явились або подовшали
        val news = lassoEdges.filter { e -> risen.none { o -> o.a.floorDistance(e.a) < 0.05 && o.b.floorDistance(e.b) < 0.05 } }
        if (news.isNotEmpty()) overlay.rise(news, parkPrefs.getInt("wallHigh", 100) / 100.0)
        risen = lassoEdges.map { it.copy() }
        applyLines()
        if (overlay.edit == Edit.LINES) showLinesBar()
        if (closed && !wasClosed) toast("Кімнату обведено по колу ✅ Підлога заповнилась")
        wasClosed = closed
    }

    private fun eraseLines() {
        val found = linesNow.count { !it.drawn }
        val items = ArrayList<Pair<String, () -> Unit>>()
        fun erase(drawn: Boolean, others: Boolean) {
            dropLasso()
            if (drawn) {
                tracker.edges.clear()
                fresh = emptyMap()
            }
            if (others) tracker.findLines = false
            applyLines()
            toast("Стерто")
        }
        items += "🗑️ Усі лінії" to { erase(true, true) }
        if (tracker.edges.isNotEmpty()) items += "Лише намальовані пальцем: ${tracker.edges.size}" to { erase(true, false) }
        if (found > 0) items += "Лише знайдені сіткою: $found" to { erase(false, true) }
        if (!tracker.findLines || tracker.hidden.isNotEmpty()) items += "↩️ Знайти лінії за сіткою знову" to {
            tracker.findLines = true
            tracker.hidden.clear()
            applyLines()
        }
        choose("Що стерти? Одну лінію - просто торкнись її", items.map { it.first }) { items[it].second() }
    }

    /** Торкнулись лінії: стираємо лише її. */
    private fun eraseLine(e: Edge) {
        AlertDialog.Builder(this).setTitle(if (e.upright) "Стерти цей кут?" else String.format(Locale.US, "Стерти цю лінію, %.1f м?", e.length))
            .setPositiveButton("Стерти") { _, _ ->
                fresh = fresh - e
                if (!tracker.edges.removeAll(arcOf(e).toSet())) tracker.hidden += e.copy()
                dropLasso()
                applyLines()
            }.setNegativeButton("Ні", null).show()
    }

    private fun onLineDrawn(e: Edge?) {
        if (e == null) {
            toast(
                if (tracker.floorY == null) "Ще не бачу підлоги. Повільно поводи камерою по підлозі"
                else if (overlay.drawUpright) "Почни знизу, там, де кут стоїть на підлозі" else "Веди пальцем по підлозі, не далі 8 м"
            )
            return
        }
        val closed = Walls.contour(tracker.edges) != null
        val done = Edges.add(tracker.edges, e, mesh?.edges?.filter { !it.drawn } ?: emptyList())
        if (done == null) {
            toast("Надто коротко. Проведи довшу лінію")
            return
        }
        // намальоване на відео ще кілька секунд уточнюємо за самим відео
        if (!mapBig) {
            fresh = fresh + (done to if (e.upright) 30 else 10)
            freshUntil = SystemClock.elapsedRealtime() + 12_000
        }
        applyLines()
        say((if (e.upright) "Вертикальний кут" else String.format(Locale.US, "Край підлоги %.1f м", e.length)) + " записано")
        if (!closed && parkPrefs.getBoolean("walls", false) && Walls.contour(tracker.edges) != null) toast("Кімнату обведено по колу ✅ Підлога заповнилась")
    }

    /** Потік worker: шукає в кадрі лінії кімнати й підсуває до них сітку. */
    private fun followLines(grey: ByteArray, w: Int, h: Int, fx: Double, fy: Double, cx: Double, cy: Double, pose: CameraPose, map: MapFrame) {
        val floor = mesh?.floorY ?: tracker.floorY ?: return
        // мітка щойно поправила місце: стара поправка під відео вже не про нього
        val eye = pose.point(Vec(0.0, 0.0, 0.0))
        val before = watchFrame
        if (before != null && (before.toMap(eye) - map.toMap(eye)).length > 0.03) watch.reset()
        watchFrame = map
        val lens = Lens3.of(pose, map, fx, fy, cx, cy, w, h)
        val hidden = depthShot
        val young = fresh
        if (young.isNotEmpty() && SystemClock.elapsedRealtime() > freshUntil) {
            fresh = emptyMap()                                // краю в кадрі не видно: лишаємо, як намалювали
            runOnUiThread { applyLines() }
            return
        }
        if (young.isNotEmpty()) {
            val left = HashMap(young)
            for ((e, n) in young) if (watch.refine(grey, lens, e, floor, hidden)) {
                if (n <= 1) left.remove(e) else left[e] = n - 1
            }
            val done = left.size < young.size
            runOnUiThread {
                // поки рахували, могли намалювати ще одну
                fresh = fresh.mapNotNull { (e, n) -> if (e in young) left[e]?.let { e to it } else e to n }.toMap()
                if (done) applyLines() else overlay.invalidate()
            }
            return
        }
        if (overlay.edit == Edit.LINES) return                // поки малюють, сітка стоїть
        watch.look(grey, lens, linesNow, floor, hidden)
        fitWanted = watch.fit
        val caught = watch.caught
        runOnUiThread { overlay.caught = caught }
    }

    /** Потік GL: сітка підпливає до потрібного місця, а не стрибає. */
    private fun glide(now: Long): Fit {
        val k = 1 - Math.exp(-(now - fitMs).coerceIn(0, 2000) / 400.0)
        fitMs = now
        fitShown = fitShown.toward(if (adapting || fresh.isNotEmpty()) fitWanted else if (scanning) Fit() else fitWanted, k)
        return fitShown
    }

    /** Кольорові квадратики з назвами й площею: те саме, що на сітці. */
    private fun legend(areas: DoubleArray): CharSequence {
        val out = SpannableStringBuilder()
        for (k in Scan.Kind.values()) {
            val m2 = areas[k.ordinal]
            if (m2 < 0.05) continue
            val from = out.length
            out.append("■ ")
            out.setSpan(ForegroundColorSpan(k.color), from, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.append(k.short + String.format(Locale.US, if (m2 < 10) " %.1f   " else " %.0f   ", m2))
        }
        return if (out.isEmpty()) "ще порожньо" else out.append("м²")
    }

    /** Переставна мітка: під час сканування показує голу поверхню, на карту не пишеться. */
    private fun isProbe(id: Int) = id == overlay.probe && !tracker.markers.containsKey(id)

    private fun chooseProbe(then: () -> Unit = {}) {
        val free = (0..11).filter { !tracker.markers.containsKey(it) }
        choose("Яка мітка буде щупом?", free.map { "Мітка $it" } + "Без щупа") { i ->
            overlay.probe = free.getOrElse(i) { -1 }
            parkPrefs.edit().putInt("probe", overlay.probe).apply()
            then()
        }
    }

    /** Вимірювання сітки текстом: за ними можна підправити програму під справжню кімнату. */
    private fun shareGrid() {
        toast("Готую файл...")
        val name = "sitka_" + SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date()) + ".csv"
        worker.execute {
            try {
                val f = store.writeFile(name) { o -> o.bufferedWriter().let { w -> scan.table(w); w.flush() } }
                runOnUiThread { share(f) }
            } catch (_: IOException) {
                runOnUiThread { toast("Файл не записався") }
            }
        }
    }

    private fun showGrid() {
        if (scanning) {
            finishScan()
            return
        }
        if (orbit != null) {
            closeEditor()
            return
        }
        val box = panel()
        var wallHigh = parkPrefs.getInt("wallHigh", 100)
        var window: AlertDialog? = null
        fun button(title: String, action: () -> Unit) = box.addView(MaterialButton(this).apply {
            text = title
            isAllCaps = false
            setOnClickListener {
                window?.dismiss()
                action()
            }
        })
        if (gridLoose && mesh != null) box.addView(small("⚠️ Не знаю, де ця сітка в кімнаті: міток нема, а стін замало, щоб упізнати. Дивись її як 3D-кімнату."))
        box.addView(small(if (mesh == null) "Сітки ще нема. Обійди кімнату з телефоном у руках, і вона намалюється." else SpannableStringBuilder("Є: ").append(scanText)))
        for (k in Scan.Kind.values()) box.addView(small("■ ${k.title}").apply {
            setTextColor(k.color)
            setPadding(0, 0, 0, 0)
        })
        box.addView(check("Підлаштовувати сітку під кути на відео", adapt) {
            adapt = it
            parkPrefs.edit().putBoolean("adapt", it).apply()
            if (!it) worker.execute {
                watch.reset()
                fitWanted = Fit()
                runOnUiThread { overlay.caught = emptySet() }
            }
        })
        box.addView(check("Накласти сітку на відео", gridOnVideo) {
            gridOnVideo = it
            parkPrefs.edit().putBoolean("grid", it).apply()
            showToggles()
        })
        slider(box, "Видимість сітки", 10, 100, (gridAlpha * 100).toInt()) {
            gridAlpha = it / 100f
            parkPrefs.edit().putInt("gridAlpha", it).apply()
        }
        button(if (mesh == null) "⏺ Сканувати кімнату" else "⏺ Досканувати ще") { startScan() }
        button("🔳 Квадратик: ${parkPrefs.getInt("gridMm", 50) / 10} см") {
            val sizes = listOf(30, 50, 100)
            choose("Розмір квадратика", listOf("3 см: дрібно, телефон гріється більше", "5 см: звичайно", "10 см: великі, найшвидше")) { i ->
                parkPrefs.edit().putInt("gridMm", sizes[i]).apply()
                worker.execute {
                    scan.resize(sizes[i] / 1000.0)
                    publishMesh()
                }
            }
        }
        button("✏️ Лінії: край підлоги й кути") { editLines() }
        button("📸 Фото кутів для прив'язки: ${tracker.corners.size}") { showCorners() }
        if (mesh != null) button("🧹 Чистка: сміття, стіни, підлога") { openCleaning() }
        button("📏 Розтягнути карту за кутами") { startTour() }
        box.addView(check("🏗️ Рівні стіни з намальованих ліній", parkPrefs.getBoolean("walls", false)) { setWalls(it) })
        slider(box, "Висота цих стін, см", 30, 300, parkPrefs.getInt("wallHigh", 100), "") { wallHigh = it }
        button("📌 Мітка-щуп: " + if (overlay.probe < 0) "нема" else "${overlay.probe}") { chooseProbe() }
        button("💡 Як краще сканувати") { showScanRules() }
        if (mesh != null) {
            button("🧊 Показати 3D-кімнату") { openRoom3d() }
            button("📤 Надіслати виміри сітки") { shareGrid() }
            button("🗑️ Стерти сітку") {
                AlertDialog.Builder(this).setTitle("Стерти сітку?").setMessage("Доведеться сканувати заново. Точки й мітки лишаться.")
                    .setPositiveButton("Стерти") { _, _ ->
                        store.grid.delete()
                        store.touch()
                        if (!tracker.located && tracker.markers.isEmpty()) startMap()
                        loadGrid()
                    }.setNegativeButton("Ні", null).show()
            }
        }
        window = AlertDialog.Builder(this).setTitle("🕸️ Сітка кімнати").setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Закрити", null).show()
        window?.setOnDismissListener {
            if (wallHigh != parkPrefs.getInt("wallHigh", 100)) {
                parkPrefs.edit().putInt("wallHigh", wallHigh).apply()
                if (parkPrefs.getBoolean("walls", false)) applyLines()
            }
        }
    }

    private fun startScan() {
        if (lens != null) {
            toast("Сканує лише стандартна камера. Перемкни 📷")
            return
        }
        if (!tracker.located && tracker.markers.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Не впізнаю кімнату")
                .setMessage("Щоб досканувати стару сітку, поводь камерою по стінах, доки зверху не з'явиться «Знаю, де я».\n\nЯкщо кімната інша або сітка погана, почни заново: стара сітка, точки й лінії зітруться.")
                .setPositiveButton("Ще пошукаю", null)
                .setNegativeButton("Почати заново") { _, _ ->
                    tracker.startSession()
                    gridLoose = true
                    startScan()
                }.show()
            return
        }
        if (!ready()) return
        val known = tracker.markers[overlay.probe]
        if (known != null) {
            val only = tracker.markers.size == 1
            AlertDialog.Builder(this).setTitle("Мітка ${known.id} уже на карті")
                .setMessage(
                    "Щуп переставляють з місця на місце, а ця мітка записана на карті як нерухома. Якщо її зрушити, робот загубиться.\n\n" +
                        if (only) "Це єдина мітка на карті! Без неї точки, периметр і сітка наступного разу пропадуть. Спершу повісь назавжди іншу мітку і покажи її камері."
                        else "Прибрати її з карти і зробити щупом?"
                )
                .setPositiveButton(if (only) "Все одно прибрати" else "Прибрати з карти") { _, _ ->
                    tracker.markers.remove(known.id)
                    store.save(tracker)
                    beginScan()
                }
                .setNeutralButton("Інший щуп") { _, _ -> chooseProbe { startScan() } }
                .setNegativeButton("Без щупа") { _, _ -> beginScan() }.show()
        } else beginScan()
    }

    private fun beginScan() {
        val go = {
            closeEditor()
            coach.reset()
            probeFinder.reset()
            probeCount = 0
            looseBefore = gridLoose
            if (gridLoose) {
                gridLoose = false
                worker.execute { scan.clear() }
                mesh = null
            }
            scanning = true
            tracker.steady = true
            misfit = false
            scanEye = null
            setPlanes(Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL)
            editBar.removeAllViews()
            add(editBar, icon("✅", "Закінчити", ON) { finishScan() })
            add(editBar, icon("👁️", "Прозорість") {
                gridAlpha = if (gridAlpha > 0.8f) 0.3f else gridAlpha + 0.3f
            })
            add(editBar, icon("✖️", "Скасувати") { cancelScan() })
            showBar(true)
            showToggles()
        }
        if (tracker.markers.isEmpty() && !hasDepth) {
            AlertDialog.Builder(this).setTitle("На карті ще нема міток")
                .setMessage("Без мітки сітка працюватиме, доки відкритий цей екран. Наступного разу вона не стане на своє місце. Краще спершу покажи камері хоч одну мітку." + if (gridLoose && mesh != null) "\n\nСтара сітка заміниться новою." else "")
                .setPositiveButton("Сканувати все одно") { _, _ -> go() }.setNegativeButton("Покажу мітку", null).show()
        } else go()
    }

    private fun showScanRules() {
        AlertDialog.Builder(this).setTitle("💡 Як краще сканувати").setMessage(
            "1. Увімкни все світло, розсунь темні кутки.\n" +
                "2. Спершу покажи камері мітку, що висить назавжди: підійди на 1-2 м і зроби крок убік. Найкраще 2-3 мітки в різних кутках.\n" +
                "3. Іди боком уздовж стін, за 1-2,5 м від них. Не крутись на місці: відстань видно лише в русі.\n" +
                "4. Веди повільно, як пензлем: знизу вгору, аж вище 1,5 м. Так стіна не сплутається з меблями.\n" +
                "5. Кожен предмет обійди з двох-трьох боків.\n" +
                "6. Сірі квадратики - невідоме: підійди й проскануй ще.\n" +
                "7. Гола стіна, білі двері, глянець: приклади мітку-щуп, потримай секунду до сигналу. Дві мітки на одній стіні заповнюють усе між ними.\n" +
                "8. Дзеркало й скло камера не бачить або бачить хибно. Їх краще завісити.\n" +
                "9. Хай люди й тварини вийдуть. Хто пройшов - зникне, коли глянеш туди ще раз.\n" +
                "10. Закінчи там, де почав, і ще раз покажи мітку.\n" +
                "11. Потім сміття прибере 🧹 Чистка. Кімнату я впізнаю за стінами й меблями, тож відскануй усі чотири стіни."
        ).setPositiveButton("Добре", null).show()
    }

    private fun setPlanes(mode: Config.PlaneFindingMode) {
        surface.queueEvent {                                  // у потоці, де працює сесія
            try {
                session?.let { s -> s.configure(s.config.apply { setPlaneFindingMode(mode) }) }
            } catch (_: Exception) {
                // лишиться попередній режим: сітка буде бідніша, але їзді це не шкодить
            }
        }
    }

    private fun endScanMode() {
        scanning = false
        tracker.steady = false
        setPlanes(Config.PlaneFindingMode.HORIZONTAL)
        worker.execute { sense.reset() }
        closeEditor()
    }

    private fun finishScan() {
        endScanMode()
        keepGrid()
        worker.execute {
            before.clear()
            publishMesh()
        }
        store.save(tracker)
        tracker.refined = false
        val n = tracker.markers.size
        toast("Сітку записано. " + if (n > 0) "Міток запам'ятав: $n. Щоб усе було у файлі, онови карту: 🗺️" else "Міток на карті нема: покажи хоч одну з 1-2 м, щоб прив'язка була швидкою")
    }

    /** Записує сітку; сам запис - у потоці worker. */
    private fun keepGrid() {
        val file = store.grid
        store.touch()
        worker.execute {
            try {
                file.outputStream().use { scan.write(it) }
            } catch (_: IOException) {
                runOnUiThread { toast("Сітку не вдалось зберегти") }
            }
        }
    }

    private fun cancelScan() {
        endScanMode()
        gridLoose = looseBefore
        loadGrid()                                            // повертаємо те, що було до сканування
    }

    private fun openRoom3d() {
        closeEditor()
        overlay.edit = Edit.ROOM
        // щоб кімната влізла по ширині екрана
        val narrow = minOf(1.0, viewWidth.toDouble() / viewHeight)
        orbit = Orbit(0.6, 0.8, (mesh?.radius ?: 3.0) / narrow * 1.8)
        editBar.removeAllViews()
        add(editBar, icon("➖", "Далі") { moveOrbit(0.0, 0.0, 1.25) })
        add(editBar, icon("➕", "Ближче") { moveOrbit(0.0, 0.0, 0.8) })
        add(editBar, icon("⬇️", "Зверху") { orbit = orbit?.let { Orbit(it.turn, 1.5, it.far) } })
        add(editBar, icon("🧹", "Чистка") { showCleaningBar() })
        add(editBar, icon("🎥", "Відео", ON) { closeEditor() })
        showBar(true)
        showToggles()
    }

    // ==================== Фото кутів ====================

    private fun loadCorners() {
        val list = tracker.corners.toList()
        cornerOk = false
        cornerMs = 0
        cornerGuess = null
        if (!openCvReady) return
        worker.execute {
            corners.clear()
            for (c in list) try {
                val b = store.find(c.photo)?.read()?.use { BitmapFactory.decodeStream(it) } ?: continue
                val grey = Photos.grey(b)
                if (Photos.striped(grey)) runOnUiThread {
                    if (tracker.corners.remove(c)) {
                        store.save(tracker)
                        toast("${c.name}: фото зіпсувала стара версія програми. Зніми цей кут ще раз")
                    }
                } else corners.add(c, grey)
                grey.release()
                b.recycle()
            } catch (_: Exception) {
                // без цього фото лишаються мітки й самі стіни
            }
        }
    }

    private fun showCorners() {
        if (tracker.corners.isEmpty()) {
            aimCorner()
            return
        }
        choose("📸 Фото кутів", listOf("➕ Зняти ще один кут", "📏 Розтягнути карту за кутами") + tracker.corners.map { "🖼️ ${it.name}, ${if (it.outer) "зовнішній" else "внутрішній"}" }) { i ->
            if (i == 0) aimCorner() else if (i == 1) startTour() else openCorner(tracker.corners[i - 2])
        }
    }

    private fun aimCorner() {
        if (pilot.active) return
        if (lens != null) {
            toast("Кут знімає лише стандартна камера. Перемкни 📷")
            return
        }
        if (scanning) {
            toast("Спершу закінчи сканування: ✅")
            return
        }
        if (!ready()) return
        if (tracker.corners.size >= 8) {
            toast("Уже 8 фото. Зайві видали")
            return
        }
        closeEditor()
        editBar.removeAllViews()
        add(editBar, icon("📸", "Зняти", ON) {
            if (floorWorldY.isNaN()) toast("Ще не бачу підлоги. Поводь камерою по підлозі")
            else {
                notice = "Знімаю, не рухай..."
                cornerBest = null
                cornerShots = 0
                cornerWanted = { shot ->
                    noticeUntil = 0
                    closeEditor()
                    markCorner(shot)
                }
            }
        })
        add(editBar, icon("✖️", "Скасувати") {
            cornerWanted = null
            noticeUntil = 0
            closeEditor()
        })
        showBar(true)
        notice = "📸 Стань за 1,5-3 м. Кут може бути внутрішній (стіни сходяться) чи зовнішній (ріг шафи, виступ). У кадрі - підлога, обидва боки і ще щось поруч: двері, розетка"
        noticeUntil = SystemClock.elapsedRealtime() + 120_000
    }

    /** Потік GL: кілька кадрів поспіль, лишається найчіткіший. Разом із тим, де стояла камера і які відстані бачила. */
    private fun snapCorner(frame: Frame, done: (CornerShot) -> Unit): Boolean {
        val s = session ?: return false
        val floor = floorWorldY
        if (floor.isNaN()) return false
        val sensor = (getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(s.cameraConfig.cameraId)
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        @Suppress("DEPRECATION")
        val degrees = (sensor - windowManager.defaultDisplay.rotation * 90 + 360) % 360
        val raw = try {
            frame.acquireCameraImage().use { Photos.copy(it, degrees) }
        } catch (_: NotYetAvailableException) {
            return false
        }
        val matrix = FloatArray(16)
        frame.camera.pose.toMatrix(matrix, 0)
        val k = frame.camera.imageIntrinsics
        val glass = Glass(raw.width, raw.height, k.focalLength[0].toDouble(), k.focalLength[1].toDouble(), k.principalPoint[0].toDouble(), k.principalPoint[1].toDouble())
        var deep: Deep? = null
        if (hasDepth) try {
            frame.acquireRawDepthImage16Bits().use { image ->
                frame.acquireRawDepthConfidenceImage().use { c ->
                    val w = image.width
                    val h = image.height
                    val mm = ShortArray(w * h)
                    val a = image.planes[0]
                    val b = c.planes[0]
                    val ab = a.buffer.order(ByteOrder.nativeOrder())
                    val bb = b.buffer
                    for (y in 0 until h) for (x in 0 until w) {
                        val sure = bb.get(y * b.rowStride + x * b.pixelStride).toInt() and 0xFF
                        mm[y * w + x] = if (sure < Scan.SURE) 0 else ab.getShort(y * a.rowStride + x * a.pixelStride)
                    }
                    val t = frame.camera.textureIntrinsics
                    val kx = w.toDouble() / t.imageDimensions[0]
                    val ky = h.toDouble() / t.imageDimensions[1]
                    deep = Deep(w, h, mm, t.focalLength[0] * kx, t.focalLength[1] * ky, t.principalPoint[0] * kx, t.principalPoint[1] * ky)
                }
            }
        } catch (_: NotYetAvailableException) {
            // без глибини відстані дадуть самі лінії
        }
        val shot = CornerShot(raw, degrees, glass, Seat.of(CameraPose(matrix)), floor, deep)
        val sharp = Pixels.sharp(raw.nv21, raw.width, raw.height)
        val best = cornerBest.let { if (it == null || sharp > it.first) sharp to shot else it }
        cornerBest = best
        if (++cornerShots < 6) return false
        cornerBest = null
        runOnUiThread { if (!isFinishing && !isDestroyed) done(best.second) }
        return true
    }

    /** Де поставити лінії спершу: на кут, який уже є на карті, або посередині. */
    private fun firstMarks(shot: CornerShot, flip: Flip): DoubleArray {
        val seat = tracker.frame.let { shot.seat.moved(it.yaw, it.shift, it.scale) }
        val floor = tracker.floorY ?: tracker.frame.toMap(Vec(0.0, shot.floor, 0.0)).y
        fun inside(p: Pair<Double, Double>) = p.first in 20.0..shot.glass.w - 20.0 && p.second in 20.0..shot.glass.h - 20.0
        val found = CornerPhoto.crossings(linesNow).mapNotNull { (c, a, b) ->
            val at = Vec(c.x, floor, c.z)
            val p = seat.pixel(at, shot.glass)?.takeIf { inside(it) } ?: return@mapNotNull null
            val top = (10 downTo 3).firstNotNullOfOrNull { k -> seat.pixel(at + Vec(0.0, k * 0.1, 0.0), shot.glass)?.takeIf { inside(it) } } ?: return@mapNotNull null
            fun end(d: Vec) = (12 downTo 2).firstNotNullOfOrNull { k -> seat.pixel(at + d * (k * 0.1), shot.glass)?.takeIf { inside(it) } }
            val ends = listOf(end(a) ?: return@mapNotNull null, end(b) ?: return@mapNotNull null).sortedBy { flip.show(it.first, it.second).first }
            at.floorDistance(seat.eye) to (listOf(p, top) + ends).flatMap { it.toList() }.toDoubleArray()
        }.minByOrNull { it.first }?.second
        return found ?: listOf(0.5 to 0.6, 0.5 to 0.25, 0.14 to 0.76, 0.86 to 0.76).flatMap { (x, y) -> flip.back(x * flip.wide, y * flip.tall).toList() }.toDoubleArray()
    }

    /** Вікно на весь екран: фото, лінії й кнопки. */
    private fun cornerWindow(view: CornerView, title: String, buttons: List<Pair<String, (android.app.Dialog) -> Unit>>) {
        val window = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        box.addView(label(15f).apply { text = title }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        box.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val bar = row()
        for ((name, action) in buttons) {
            val (picture, text) = name.split(" ", limit = 2)
            add(bar, icon(picture, text, if (picture == "✅") ON else OFF) { action(window) }, 62)
        }
        box.addView(bar)
        window.setContentView(box)
        window.show()
    }

    private fun markCorner(shot: CornerShot, save: (CornerShot, DoubleArray, android.app.Dialog) -> Unit = ::saveCorner, again: () -> Unit = ::aimCorner) {
        val flip = Flip(shot.glass.w, shot.glass.h, shot.degrees)
        val picture = try {
            Photos.bitmap(shot.raw)
        } catch (_: Exception) {
            toast("Фото не вийшло, спробуй ще раз")
            return
        }
        val view = CornerView(this, picture, flip, firstMarks(shot, flip)) { marks ->
            val m = CornerPhoto.read(shot.seat, shot.glass, marks, shot.floor)
            m.error ?: if (CornerPhoto.isOuter(shot.seat.eye, m.corner, m.left, m.right)) "Кут зовнішній. Лінії веди до країв меблів чи стіни" else "Кут внутрішній"
        }
        cornerWindow(
            view, "Жовту точку постав у кут на підлозі. Рожеву веди вгору по куту, білі - уздовж країв підлоги. Ріг шафи чи виступ стіни - торкнись 🔀",
            listOf("✅ Записати" to { w -> save(shot, view.marks.copyOf(), w) }, "🔀 Вид кута" to { _ -> view.turnOver() }, "🔄 Перезняти" to { w ->
                w.dismiss()
                again()
            }, "✖️ Скасувати" to { w -> w.dismiss() })
        )
    }

    /** Розмічене фото на карті, яка лежить у світі ARCore як f. */
    private fun photoOf(name: String, file: String, shot: CornerShot, m: CornerPhoto.Companion.Marked, marks: DoubleArray, f: MapFrame, floor: Double): CornerPhoto {
        val at = f.toMap(m.corner).let { Vec(it.x, floor, it.z) }
        val seat = shot.seat.moved(f.yaw, f.shift, f.scale).let { s -> Seat(Vec(s.eye.x, floor + (shot.seat.eye.y - shot.floor) * f.scale, s.eye.z), s.right, s.down, s.ahead) }
        return CornerPhoto(name, file, shot.degrees, shot.glass, seat, marks, at, f.turn(m.left), f.turn(m.right), shot.deep?.scaled(f.scale))
    }

    private fun cornerFile(name: String) = MapStore.safe(name).replace(' ', '_') + "_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()) + ".jpg"

    private fun saveCorner(shot: CornerShot, marks: DoubleArray, window: android.app.Dialog) {
        val m = CornerPhoto.read(shot.seat, shot.glass, marks, shot.floor)
        if (m.error != null) {
            toast(m.error)
            return
        }
        val f = tracker.frame
        val c = f.toMap(m.corner)
        val known = CornerPhoto.known(linesNow, c, f.turn(m.left), f.turn(m.right))
        val name = "Кут " + (1..99).first { n -> tracker.corners.none { it.name == "Кут $n" } }
        // спершу перевіряємо фото: якщо воно не годиться, на карті нічого не міняємо
        fun keep(turn: Double, shift: Vec, then: () -> Unit) {
            window.dismiss()
            val file = cornerFile(name)
            val floor = tracker.floorY ?: c.y
            val photo = photoOf(name, file, shot, m, marks, MapFrame(turn, shift, f.scale), floor)
            worker.execute {
                val good = try {
                    store.writeFile(file) { Photos.save(shot.raw, it) }
                    val grey = Photos.grey(shot.raw)
                    corners.add(photo, grey).also { grey.release() }
                } catch (_: Exception) {
                    false
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (good) {
                        then()
                        tracker.corners += photo
                        store.save(tracker)
                        say("📸 $name записано. Тепер карта прив'язується і за ним")
                        if (tracker.corners.size < 2) toast("Зніми ще 1-3 кути з інших боків кімнати: тоді прив'язка буде всюди")
                    } else toast("На цьому фото замало деталей, щоб його впізнати. Зніми так, щоб було видно двері, меблі чи розетку")
                }
            }
        }

        fun draw() {
            val outer = CornerPhoto.isOuter(shot.seat.eye, m.corner, m.left, m.right)
            val lines = listOf(m.leftEnd to m.right, m.rightEnd to m.left).map { (end, other) ->
                val e = Edge(c, f.toMap(end), false)
                // підлога: між стінами внутрішнього кута або зовні від зовнішнього
                val o = f.turn(other).let { it - e.along * it.dot(e.along) }.let { it * (1 / maxOf(1e-9, it.length)) }
                e.inward = if (outer) o * -1.0 else o
                e
            }
            // ту саму лінію, проведену раніше, замінюємо новою, не коротшою
            for (e in lines) for (old in tracker.edges.filter { Edges.same(e, it) }) {
                val far = listOf(old.a, old.b).maxOf { (it - e.a).dot(e.along) }
                if (far > (e.b - e.a).dot(e.along)) e.b = e.a + e.along * far
                tracker.edges.remove(old)
            }
            tracker.edges.removeAll { it.upright && it.a.floorDistance(c) < 0.2 }
            tracker.edges += lines
            val middle = (lines[0].inward + lines[1].inward).let { it * (1 / maxOf(1e-9, it.length)) }
            tracker.edges += Edge(c, Vec(c.x, c.y + (m.top - shot.floor).coerceIn(0.3, 3.0), c.z), true, middle)
            applyLines()
        }
        if (known == null) {
            keep(f.yaw, f.shift) { draw() }
            return
        }
        fun moveMap() {
            val turn = f.yaw + known.turn
            val e = (m.corner * f.scale).turned(turn)
            val now = SystemClock.elapsedRealtime()
            val shift = Vec(known.corner.x - e.x, f.shift.y, known.corner.z - e.z)
            keep(turn, shift) {
                tracker.byRoom(turn, shift.x, shift.z, now, "фото «$name»")
                rememberFrame()
                worker.execute {
                    sense.reset()
                    watch.reset()
                }
                fitWanted = Fit()
            }
        }
        if (known.off < 0.015 && abs(known.turn) < 0.01) {
            moveMap()
            return
        }
        AlertDialog.Builder(this).setTitle(String.format(Locale.US, "На карті цей кут за %.0f см", known.off * 100))
            .setMessage(
                "На карті вже є лінії цього кута, але стоять вони не там, де ти позначив на фото.\n\n" +
                    "«Посунути карту» - сітка й лінії правильні, просто вся карта з'їхала.\n\n«Поправити лінії» - карта стоїть добре, а ці лінії намальовано неточно."
            )
            .setPositiveButton("Посунути карту") { _, _ -> moveMap() }
            .setNegativeButton("Поправити лінії") { _, _ ->
                keep(f.yaw, f.shift) {
                    for (e in known.lines) if (!tracker.edges.remove(e)) tracker.hidden += e.copy()
                    tracker.edges.removeAll { it.upright && it.a.floorDistance(known.corner) < 0.3 }
                    draw()
                }
            }
            .setNeutralButton("Ще поправлю фото", null).show()
    }

    private fun openCorner(c: CornerPhoto) {
        val b = try {
            store.find(c.photo)?.read()?.use { BitmapFactory.decodeStream(it) }
        } catch (_: IOException) {
            null
        }
        fun delete() {
            tracker.corners.remove(c)
            store.save(tracker)
            worker.execute { corners.remove(c.name) }
            toast("${c.name} видалено")
        }
        if (b == null) {
            AlertDialog.Builder(this).setTitle("Файл фото не знайдено").setMessage("Без нього за цим кутом прив'язатись не можна.")
                .setPositiveButton("Видалити") { _, _ -> delete() }.setNegativeButton("Закрити", null).show()
            return
        }
        val shown = if (c.degrees == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(c.degrees.toFloat()) }, true)
        cornerWindow(CornerView(this, shown, Flip(c.glass.w, c.glass.h, c.degrees), c.marks.copyOf(), true), c.name, listOf("🗑️ Видалити" to { w ->
            w.dismiss()
            delete()
        }, "✅ Готово" to { w -> w.dismiss() }))
    }

    /**
     * Бачили два й більше кутів за кілька хвилин: звідси видно, у скільки разів ARCore цього разу міряє
     * інакше, ніж коли записували карту. Підганяємо масштаб, щоб далекі кути теж стали на місце.
     */
    private fun tuneScale(now: Long) {
        looks.values.removeAll { now - it.ms > 180_000 }
        if (looks.size < 2 || scanning) return
        val list = looks.values.toList()
        val k = Stretch.scale(list)
        if (k == null) {
            if (!toldStretch && Stretch.problem(list).let { it != null && !it.contains("близько") }) {
                toldStretch = true
                toast("Карта помітно відрізняється від кімнати. Виправ: 🕸️ → 📏 Розтягнути карту")
            }
            return
        }
        if (abs(k - tracker.scale) < 0.004) return
        val before = tracker.scale
        tracker.rescale(k)
        rememberFrame()
        if (abs(k - before) > 0.01) say(String.format(Locale.US, "📏 Підігнав розмір карти за кутами: на %.1f%%", abs(1 / k - 1 / before) * 100))
    }

    // ==================== Розтягуємо карту за кутами ====================

    private fun startTour() {
        if (pilot.active) return
        if (lens != null) {
            toast("Потрібна стандартна камера. Перемкни 📷")
            return
        }
        if (scanning) {
            toast("Спершу закінчи сканування: ✅")
            return
        }
        if (tracker.corners.size < 2) {
            AlertDialog.Builder(this).setTitle("📏 Розтягнути карту")
                .setMessage("Для цього треба щонайменше два фото кутів, знятих у різних місцях кімнати. Зараз їх ${tracker.corners.size}.")
                .setPositiveButton("📸 Зняти кут") { _, _ -> aimCorner() }.setNegativeButton("Закрити", null).show()
            return
        }
        closeEditor()
        val t = Tour(tracker.corners.map { it.name })
        t.wantMs = SystemClock.elapsedRealtime()
        tour = t
        tourLeft = t.left.toSet()
        cornerMs = 0
        showTourBar()
        voice.say("Покажи мені кути кімнати, один за одним.")
    }

    private fun endTour() {
        tour = null
        tourLeft = null
        tourShown = ""
        if (::tourPicture.isInitialized) tourPicture.visibility = View.GONE
    }

    private fun showTourBar() {
        val t = tour ?: return
        editBar.removeAllViews()
        add(editBar, icon("📸", "Позначу сам") { tourShot() })
        add(editBar, icon("⏭️", "Пропустити") { tourNext()?.let { c -> skipCorner(c.name) } })
        if (t.looks.size >= 2) add(editBar, icon("✅", "Розтягнути", ON) { finishTour() })
        add(editBar, icon("✖️", "Скасувати") {
            endTour()
            closeEditor()
        })
        showBar(true)
    }

    /** Який кут показати далі: найближчий із тих, що лишились. */
    private fun tourNext(): CornerPhoto? = tour?.left?.mapNotNull { n -> tracker.corners.firstOrNull { it.name == n } }?.minByOrNull { it.corner.floorDistance(tracker.position) }

    private fun tourText(now: Long): String {
        val t = tour ?: return ""
        val done = t.all.joinToString(" ") { n -> if (n in t.looks) "✅" else if (n in t.skipped) "⏭️" else "▫️" }
        val c = tourNext() ?: return "📏 $done Рахую..."
        if (tourShown != c.name) showTourPicture(c)
        val g = tracker.guideTo(c.corner)
        val where = if (tracker.located) String.format(Locale.US, ": %.1f м, %s", g.distance, turnText(g.turn)) else ""
        val time = if (t.startMs == 0L) "" else " · ${(now - t.startMs) / 1000} с"
        return "📏 $done$time\n👉 Покажи ${c.name}$where" + when {
            tracker.located && g.distance > 3.5 -> "\nПідійди ближче, на 1,5-3 м"
            now - t.wantMs > 15_000 -> "\nНе впізнаю? Стань там, звідки знімав, або торкнись 📸 і познач лінії сам"
            else -> ""
        }
    }

    /** Маленьке фото кута, який треба показати. */
    private fun showTourPicture(c: CornerPhoto) {
        tourShown = c.name
        tourPicture.visibility = View.GONE
        worker.execute {
            val b = try {
                store.find(c.photo)?.read()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 4 }) }
                    ?.let { b -> if (c.degrees == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(c.degrees.toFloat()) }, true) }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (b != null && tour != null && tourShown == c.name && !isDestroyed) {
                    tourPicture.setImageBitmap(b)
                    tourPicture.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun tourShot() {
        val c = tourNext() ?: return
        if (floorWorldY.isNaN()) {
            toast("Ще не бачу підлоги. Поводь камерою по підлозі")
            return
        }
        cornerBest = null
        cornerShots = 0
        toast("Знімаю ${c.name}, не рухай...")
        cornerWanted = { shot -> markCorner(shot, { s, marks, w -> tourMarked(c, s, marks, w) }, { tourShot() }) }
    }

    private fun tourMarked(c: CornerPhoto, shot: CornerShot, marks: DoubleArray, window: android.app.Dialog) {
        val m = CornerPhoto.read(shot.seat, shot.glass, marks, shot.floor)
        if (m.error != null) {
            toast(m.error)
            return
        }
        // поворот світу на карту за самими стінами цього кута
        val a = wrapAngle(c.left.azimuth - m.left.azimuth)
        val b = wrapAngle(c.right.azimuth - m.right.azimuth)
        if (abs(wrapAngle(a - b)) > 0.25 || CornerPhoto.isOuter(shot.seat.eye, m.corner, m.left, m.right) != c.outer) {
            toast("Це не схоже на ${c.name}. Звір із маленьким фото ліворуч")
            return
        }
        window.dismiss()
        val t = tour ?: return
        val turn = wrapAngle(a + wrapAngle(b - a) / 2)
        // кут позначено пальцем: напрямок стін грубіший, тож поворот беремо з карти, якщо вона вже стоїть
        val spin = if (tracker.located && abs(wrapAngle(turn - tracker.frame.yaw)) < 0.3) tracker.frame.yaw else turn
        t.shots[c.name] = shot to marks
        tourSeen(CornerLook(c.name, c.corner, shot.seat.eye, c.corner, spin, SystemClock.elapsedRealtime(), m.corner))
    }

    private fun skipCorner(name: String) {
        val t = tour ?: return
        t.skipped += name
        nextCorner("Пропустив $name.")
    }

    private fun tourSeen(l: CornerLook) {
        val t = tour ?: return
        if (l.name in t.looks) return
        if (t.startMs == 0L) t.startMs = l.ms
        t.looks[l.name] = l
        nextCorner("✅ ${l.name} є.")
    }

    private fun nextCorner(done: String) {
        val t = tour ?: return
        t.wantMs = SystemClock.elapsedRealtime()
        tourLeft = t.left.toSet()
        val next = tourNext()
        if (next != null) {
            toast("$done Тепер покажи ${next.name}")
            voice.say("${done.removePrefix("✅ ")} Тепер покажи ${next.name}.")
            showTourBar()
        } else if (t.looks.size >= 2) finishTour()
        else {
            toast("Замало кутів: треба щонайменше два")
            endTour()
            closeEditor()
        }
    }

    private fun finishTour() {
        val t = tour ?: return
        val list = t.looks.values.toList()
        val s = Stretch.of(list, tracker.floorY ?: 0.0)
        if (s == null) {
            val why = Stretch.problem(list) ?: "Не вийшло"
            val close = why.contains("близько") && t.left.isNotEmpty()
            AlertDialog.Builder(this).setTitle("Карту не чіпав").setMessage(why).setPositiveButton("Добре") { _, _ ->
                if (!close) {
                    endTour()
                    closeEditor()
                }
            }.show()
            return
        }
        // щоб можна було повернути
        val oldText = store.copy(tracker)
        val oldFrame = tracker.frame
        val oldGrid = java.util.concurrent.atomic.AtomicReference<ByteArray>()
        val shots = HashMap(t.shots)
        endTour()
        closeEditor()
        tracker.stretch(s)
        // кути, позначені пальцем, дістають свіже фото: старе вже не впізнавалось
        val news = ArrayList<Pair<CornerPhoto, CornerShot>>()
        for ((name, v) in shots) {
            val (shot, marks) = v
            val m = CornerPhoto.read(shot.seat, shot.glass, marks, shot.floor)
            val i = tracker.corners.indexOfFirst { it.name == name }
            if (m.error != null || i < 0) continue
            val photo = photoOf(name, cornerFile(name), shot, m, marks, tracker.frame, tracker.floorY ?: 0.0)
            news += photo to shot
        }
        rememberFrame()
        looks.clear()
        val all = tracker.corners.toList()
        val shape = shapeOf()
        worker.execute {
            if (!scan.empty) oldGrid.set(java.io.ByteArrayOutputStream().also { scan.write(it) }.toByteArray())
            before.clear()
            if (!scan.empty) scan.stretch(s)
            shape()
            corners.renew(all, s.grow)
            for ((photo, shot) in news) try {
                store.writeFile(photo.photo) { Photos.save(shot.raw, it) }
                val grey = Photos.grey(shot.raw)
                if (corners.add(photo, grey)) runOnUiThread {
                    val i = tracker.corners.indexOfFirst { it.name == photo.name }
                    if (i >= 0) tracker.corners[i] = photo
                    store.save(tracker)
                }
                grey.release()
            } catch (_: Exception) {
                // лишиться старе фото
            }
            watch.reset()
            fitWanted = Fit()
            sense.reset()
            publishMesh()
        }
        store.save(tracker)
        keepGrid()
        val percent = (s.grow - 1) * 100
        val text = String.format(
            Locale.US, "Карта %s ✅\n%s на %.1f%%, найбільша похибка була %.0f см",
            if (percent >= 0) "розтягнулася" else "стиснулася", if (percent >= 0) "Більша" else "Менша", abs(percent), s.worst * 100
        )
        notice = text
        noticeUntil = SystemClock.elapsedRealtime() + 60_000
        voice.say(if (percent >= 0) "Карта розтягнулася." else "Карта стиснулася.")
        editBar.removeAllViews()
        add(editBar, icon("✅", "Зберегти", ON) {
            noticeUntil = 0
            closeEditor()
            if (store.name.isNotEmpty()) writeMap(store.name) else toast("Збережено. Щоб була у файлі: 🗺️ → зберегти карту")
        })
        add(editBar, icon("↩️", "Як було") {
            noticeUntil = 0
            closeEditor()
            target = null
            store.restore(oldText, tracker)
            tracker.putBack(oldFrame)
            rememberFrame()
            val back = shapeOf()
            loadCorners()
            worker.execute {
                scan.clear()
                oldGrid.get()?.let { scan.read(it.inputStream()) }
                back()
                watch.reset()
                sense.reset()
                publishMesh()
            }
            keepGrid()
            toast("Повернув карту, як була")
        })
        showBar(true)
    }

    /** Кут упізнано: карта стає за ним. */
    private fun onCorner(s: CornerFinder.Seen, seat: Seat, now: Long) {
        if (s.corner !in tracker.corners) return
        val look = CornerLook(s.corner.name, s.corner.corner, seat.eye, s.fix.eye, s.fix.turn, now)
        if (tour != null) {
            if (s.fix.eye.floorDistance(s.corner.corner) < 4.5) tourSeen(look)
            return
        }
        val first = !tracker.located
        val (far, angle) = tracker.gap(s.place)
        val big = !first && (far > 0.35 || angle > 0.2)
        if (big) {
            // карта сильно не там: перепитуємо другим кадром
            val g = cornerGuess
            val eye = tracker.toWorld(tracker.position) * tracker.scale
            cornerGuess = s.place
            if (g == null || (g.of(eye) - s.place.of(eye)).length > 0.2 || abs(wrapAngle(g.turn - s.place.turn)) > 0.1) {
                cornerOk = false
                return
            }
            if (pilot.active) {
                stopDriving("Зупинив: щойно уточнив, де я. Запусти їзду ще раз")
                voice.say("Я уточнив, де я. Запусти їзду ще раз.")
            }
        }
        cornerGuess = null
        cornerOk = true
        misfit = false
        val moved = tracker.byRoom(s.place.turn, s.place.x, s.place.z, now, "фото «${s.corner.name}»")
        rememberFrame()
        if (big || first) {
            worker.execute {
                sense.reset()
                watch.reset()
            }
            fitWanted = Fit()
            say(if (first) "Впізнав ${s.corner.name}. Знаю, де я" else String.format(Locale.US, "Виправив місце за фото: %.1f м, %.0f°", far, Math.toDegrees(angle)))
        }
        if (moved.isNotEmpty()) store.save(tracker)
        looks[look.name] = look
        tuneScale(now)
    }

    // ==================== Чищення сітки ====================

    private fun openCleaning() {
        if (mesh == null) {
            toast("Сітки ще нема: 🕸️ → Сканувати кімнату")
            return
        }
        openRoom3d()
        showCleaningBar()
    }

    private fun showCleaningBar() {
        val walls = parkPrefs.getInt("align", 0)
        val floor = parkPrefs.getInt("floor", 0)
        editBar.removeAllViews()
        add(editBar, icon("🧽", "Дрібне ${parkPrefs.getInt("dustPart", 25)}%") { dust() })
        add(editBar, icon("🧱", if (walls > 0) "Стіни $walls%" else "Стіни", if (walls > 0) ON else OFF) {
            setShape("align", if (walls > 0) 0 else parkPrefs.getInt("alignSet", 100))
        })
        add(editBar, icon("🟩", if (floor > 0) "Підлога $floor%" else "Підлога", if (floor > 0) ON else OFF) {
            setShape("floor", if (floor > 0) 0 else parkPrefs.getInt("floorSet", 70))
        })
        add(editBar, icon("👁️", "Що лишити", if (parkPrefs.getInt("kinds", ALL_KINDS) != ALL_KINDS) ON else OFF) { askKinds() })
        add(editBar, icon("⚙️", "Відсотки") { askCleaning() })
        add(editBar, icon("↩️", "Назад") { undoDust() })
        add(editBar, icon("✅", "Готово", ON) { closeEditor() })
        showBar(true)
    }

    private fun setShape(key: String, percent: Int) {
        parkPrefs.edit().putInt(key, percent).apply()
        if (percent > 0 && linesNow.isEmpty()) toast("Ліній підлоги нема: проведи їх ✏️ або ✏️ → 🗑️ → «Знайти лінії за сіткою знову»")
        else toast(
            (if (key == "align") "Стіни: " else "Підлога: ") + if (percent == 0) "як наскановано"
            else if (key == "align") "рівняю по лінії на $percent%" else "рівняю і прибираю нерівності на $percent%"
        )
        applyLines()
        showCleaningBar()
    }

    /** Стирає частину дрібних шматків, які ні до чого не торкаються. Кожен дотик - ще частина. */
    private fun dust() {
        if (!cleaning.compareAndSet(false, true)) return
        val part = parkPrefs.getInt("dustPart", 25) / 100.0
        val most = parkPrefs.getInt("dustMost", 10)
        worker.execute {
            try {
                val copy = java.io.ByteArrayOutputStream().also { scan.write(it) }.toByteArray()
                val (gone, left) = scan.dust(part, most)
                if (gone > 0) {
                    before.addLast(copy)
                    while (before.size > 8) before.removeFirst()
                    publishMesh()
                }
                runOnUiThread {
                    if (gone > 0) keepGrid()
                    toast(if (gone == 0) "Дрібних шматків більше нема" else "Стерто шматків: $gone. Ще лишилось: $left")
                }
            } catch (_: Exception) {
                runOnUiThread { toast("Не вийшло") }
            } finally {
                cleaning.set(false)
            }
        }
    }

    /** Які поверхні лишити на сітці: решта зникає, але скан пам'ятає все. */
    private fun askKinds() {
        val box = panel()
        var kinds = parkPrefs.getInt("kinds", ALL_KINDS)
        var one = parkPrefs.getBoolean("oneWall", false)
        val areas = mesh?.raw?.let { t -> DoubleArray(Scan.Kind.values().size).also { a -> for (i in 0 until t.n) a[t.kindOf(i).ordinal] += (t.half[i] / 0.47).let { it * it } } }
        box.addView(small("Зніми галочку, і ці квадратики зникнуть із сітки, карти й 3D. Повернути можна будь-коли."))
        for (k in Scan.Kind.values()) box.addView(check("■ ${k.title}" + (areas?.let { String.format(Locale.US, ", %.1f м²", it[k.ordinal]) } ?: ""), kinds shr k.ordinal and 1 == 1) { on ->
                kinds = if (on) kinds or (1 shl k.ordinal) else kinds and (1 shl k.ordinal).inv()
        }.apply { setTextColor(k.color) })
        box.addView(check("Бік меблів і кругле показувати як стіну", one) { one = it })
        box.addView(small("Парктронік і далі бачить усе, що стоїть попереду: він міряє відстань наживо, а не за сіткою."))
        fun keep() {
            parkPrefs.edit().putInt("kinds", kinds).putBoolean("oneWall", one).apply()
            applyLines()
            if (overlay.edit == Edit.ROOM) showCleaningBar()
        }
        AlertDialog.Builder(this).setTitle("👁️ Що лишити на сітці").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Готово") { _, _ -> keep() }
            .setNeutralButton("Лише підлога і стіна") { _, _ ->
                kinds = (1 shl Scan.Kind.FLOOR.ordinal) or (1 shl Scan.Kind.WALL.ordinal)
                one = true
                keep()
            }
            .setNegativeButton("Усе") { _, _ ->
                kinds = ALL_KINDS
                one = false
                keep()
            }.show()
    }

    private fun undoDust() {
        if (!cleaning.compareAndSet(false, true)) return
        val shape = shapeOf()
        worker.execute {
            try {
                val old = before.removeLastOrNull()
                if (old != null) {
                    scan.read(old.inputStream())
                    shape()
                    publishMesh()
                }
                runOnUiThread {
                    if (old != null) keepGrid()
                    toast(if (old == null) "Повертати нема чого" else "Повернув останнє стерте")
                }
            } finally {
                cleaning.set(false)
            }
        }
    }

    private fun askCleaning() {
        val box = panel()
        var part = parkPrefs.getInt("dustPart", 25)
        var most = parkPrefs.getInt("dustMost", 10)
        var walls = parkPrefs.getInt("align", 0).let { if (it == 0) parkPrefs.getInt("alignSet", 100) else it }
        var floor = parkPrefs.getInt("floor", 0).let { if (it == 0) parkPrefs.getInt("floorSet", 70) else it }
        slider(box, "🧽 За один дотик стирати дрібних шматків", 1, 50, part) { part = it }
        slider(box, "Дрібний шматок - це квадратиків не більше", 1, 10, most, "") { most = it }
        slider(box, "🧱 Рівняти стіни по лінії підлоги", 1, 100, walls) { walls = it }
        slider(box, "🟩 Рівняти підлогу й прибирати нерівності", 1, 100, floor) { floor = it }
        box.addView(small("🧽 стирає назавжди, але ↩️ повертає. 🧱 і 🟩 саму сітку не псують: торкнись ще раз, і буде як наскановано.\n\nЩо більший відсоток підлоги, то вищі горбики зникають і більші дірки заповнюються. Меблі лишаються."))
        AlertDialog.Builder(this).setTitle("⚙️ Чистка").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Готово") { _, _ ->
                val e = parkPrefs.edit().putInt("dustPart", part).putInt("dustMost", most).putInt("alignSet", walls).putInt("floorSet", floor)
                if (parkPrefs.getInt("align", 0) > 0) e.putInt("align", walls)
                if (parkPrefs.getInt("floor", 0) > 0) e.putInt("floor", floor)
                e.apply()
                applyLines()
                showCleaningBar()
            }.setNegativeButton("Закрити", null).show()
    }

    private fun moveOrbit(turn: Double, lift: Double, zoom: Double) {
        val o = orbit ?: return
        orbit = Orbit(o.turn + turn, (o.lift + lift).coerceIn(-0.2, 1.5), (o.far * zoom).coerceIn(1.0, 40.0))
    }

    // ==================== Фото точок ====================

    /** Просить наступний кадр камери; done викликається в головному потоці. */
    private fun takePhoto(done: (Bitmap) -> Unit) {
        photoWanted = done
    }

    private fun keepPhoto(p: MapPoint, b: Bitmap) {
        val name = MapStore.safe(p.name).ifEmpty { "tochka" } + "_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()) + ".jpg"
        // старе фото не чіпаємо: на нього може посилатися збережений файл карти
        worker.execute {
            try {
                store.writeFile(name) { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                runOnUiThread {
                    p.photo = name
                    store.save(tracker)
                }
            } catch (_: IOException) {
                runOnUiThread { toast("Фото точки не вдалось зберегти") }
            }
        }
    }

    private fun pictureView(b: Bitmap) = ImageView(this).apply {
        setImageBitmap(b)
        adjustViewBounds = true
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun showPhoto(p: MapPoint) {
        val file = store.find(p.photo)
        val saved = try {
            file?.read()?.use { BitmapFactory.decodeStream(it) }
        } catch (_: IOException) {
            null
        }
        if (saved == null) {
            toast("Фото цієї точки ще нема. Стань на неї і вибери «Зняти фото»")
            return
        }
        val box = panel()
        // де ця точка на карті
        box.addView(RoomMapView(this).apply {
            route = this@RoomActivity.overlay.route
            show(tracker, p)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(180)))
        box.addView(pictureView(saved))
        val bad = openCvReady && Photos.striped(saved)
        if (bad) box.addView(small("⚠️ Це фото зіпсувала стара версія програми. Стань на точку і вибери «Зняти фото» ще раз."))
        AlertDialog.Builder(this).setTitle("📍 ${p.name}").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(if (bad) "Зрозуміло" else "Звірити з тим, що видно") { _, _ -> if (!bad) comparePhoto(p, saved) }
            .setNegativeButton("Закрити", null).show()
    }

    private fun comparePhoto(p: MapPoint, saved: Bitmap) {
        if (!running) {
            toast("Потрібна стандартна камера")
            return
        }
        takePhoto { now ->
            worker.execute {
                val m = try {
                    Photos.compare(saved, now)
                } catch (_: Exception) {
                    null
                }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    val box = panel()
                    val near = if (tracker.located) String.format(Locale.US, "За картою до точки %.1f м.", tracker.position.floorDistance(p.pos)) else ""
                    box.addView(small(
                        when (m?.same) {
                            2 -> "✅ Те саме місце: збіглось ${m.points} деталей. $near"
                            1 -> "🤔 Схоже, але не певен: збіглось ${m.points} деталей. $near"
                            0 -> "❌ Не схоже. Стань на точку і дивись у той самий бік. $near"
                            else -> "Порівняти не вдалось."
                        }
                    ).apply { textSize = 16f })
                    box.addView(small("Було:"))
                    box.addView(pictureView(saved))
                    box.addView(small("Зараз:"))
                    box.addView(pictureView(now))
                    AlertDialog.Builder(this).setTitle("Звірка: ${p.name}").setView(ScrollView(this).apply { addView(box) })
                        .setPositiveButton("Добре", null).show()
                }
            }
        }
    }

    // ==================== Вибір камери ====================

    private fun chooseCamera() {
        val all = try {
            wide.lenses()
        } catch (_: Exception) {
            emptyList()
        }
        val main = all.firstOrNull { it.main }
        val others = all.filter { !it.main }
        val names = listOf("📷 Стандартна" + (main?.let { " (${it.degrees}°)" } ?: "") + ": карта і їзда") + others.map {
            (if (main == null || it.degrees >= main.degrees) "🌐 Ширококутна" else "🔭 Телефото") + " (${it.degrees}°): лише дивитись"
        }
        if (others.isEmpty()) toast("Телефон показує застосункам лише стандартну камеру")
        choose("Камера", names) { i -> useLens(others.getOrNull(i - 1)) }
    }

    private fun useLens(l: WideCamera.Lens?) {
        if (l == lens) return
        if (scanning) finishScan()
        closeEditor()
        if (l != null) {
            driver.release()
            Board.release()
            stopAr()
            lens = l
            surface.visibility = View.GONE
            wideView.visibility = View.VISIBLE
            wide.open(l)
            overlay.show(tracker, null, emptyList(), null)
            map.visibility = View.GONE
            guide.visibility = View.GONE
            status.text = "Ширококутна камера: лише перегляд. Щоб їхати, перемкни на стандартну"
        } else {
            lens = null
            wide.close()
            wideView.visibility = View.GONE
            surface.visibility = View.VISIBLE
            map.visibility = View.VISIBLE
            // телефон звільняє камеру не миттєво
            ticker.postDelayed({ if (!isFinishing && lens == null && !running) startAr() }, 400)
        }
        showParkLines()
        showToggles()
    }

    // ==================== Карти ====================

    private fun openMaps() {
        val old = Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q
        val p = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (old && ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) askStorage.launch(p)
        else showMaps()
    }

    private fun showMaps() {
        val names = store.names()
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (store.name.isNotEmpty()) items += "💾 Оновити файл «${store.name}»" to { writeMap(store.name) }
        items += "➕ Зберегти як новий файл" to { askMapName("") { writeMap(it) } }
        items += "📄 Почати порожню карту" to {
            askChanges("Почати порожню?") {
                store.openEmpty(tracker)
                mapOpened("Карта порожня")
            }
        }
        items += "📁 Папка для всіх файлів: ${store.folderTitle}" + (if (store.folderLost) " ⚠️ недоступна" else "") to { askFolder() }
        items += "📂 Відкрити файл з іншого місця" to { pickMap.launch(arrayOf("*/*")) }
        for (n in names) items += "🗺️ $n" + (if (n == store.name) "  ← відкрита" else "") to { showMap(n) }
        val now = if (store.name.isEmpty()) "ще не у файлі" else "«${store.name}»" + if (store.changed) ", є незбережені зміни" else ""
        choose("Карта: $now", items.map { it.first }) { items[it].second() }
    }

    private fun askFolder() {
        val b = AlertDialog.Builder(this).setTitle("📁 Папка для всіх файлів")
            .setMessage(
                "Зараз: ${store.folderTitle}" + (if (store.folderLost) "\n⚠️ Папка недоступна. Поки що файли пишуться в Документи/GiroNavi." else "") +
                    "\n\nСюди йдуть карти, сітка, фото точок і журнали поїздок.\n\nУ вікні, що відкриється, зайди в потрібну папку або створи нову і натисни «Використати цю папку». Саму пам'ять телефона чи всю папку «Завантаження» Android вибрати не дає, лише папку всередині."
            )
            .setPositiveButton("Вибрати папку") { _, _ ->
                try {
                    pickFolder.launch(null)
                } catch (_: Exception) {
                    toast("На телефоні вимкнено програму «Файли», тому вибрати папку не можна")
                }
            }
            .setNegativeButton("Закрити", null)
        if (store.custom) b.setNeutralButton("Звичайна") { _, _ -> changeFolder(null) }
        b.show()
    }

    private fun useFolder(uri: Uri) {
        try {
            // доступ лишається й після перезапуску телефона
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            toast("Android не дав постійного доступу до цієї папки. Вибери іншу")
            return
        }
        changeFolder(uri)
    }

    private fun changeFolder(uri: Uri?) {
        val before = store.folder
        store.setFolder(uri)
        if (store.folderLost) {
            toast("Папка не відкривається. Вибери іншу")
            return
        }
        toast("Файли тепер тут: ${store.folderTitle}")
        worker.execute {
            val old = store.elsewhere(before)
            if (old.isNotEmpty()) runOnUiThread {
                if (!isFinishing) AlertDialog.Builder(this).setTitle("Скопіювати наявні файли?")
                    .setMessage("У попередній папці є файли: ${old.size}. Скопіювати їх у «${store.folderTitle}»? Старі лишаться на місці.")
                    .setPositiveButton("Скопіювати") { _, _ ->
                        worker.execute {
                            val n = store.bring(old)
                            runOnUiThread { toast("Скопійовано файлів: $n з ${old.size}") }
                        }
                    }.setNegativeButton("Ні", null).show()
            }
        }
    }

    private fun showMap(n: String) {
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "📂 Відкрити" to {
            askChanges("Відкрити «$n»?") {
                val text = try {
                    store.fileOf(n)?.read()?.use { it.readBytes().toString(Charsets.UTF_8) }
                } catch (_: IOException) {
                    null
                }
                openMap(n, text)
            }
        }
        items += "💾 Оновити: записати сюди теперішню карту" to {
            AlertDialog.Builder(this).setTitle("Оновити «$n»?").setMessage("Старий вміст файлу заміниться теперішньою картою.")
                .setPositiveButton("Оновити") { _, _ -> writeMap(n) }.setNegativeButton("Ні", null).show()
        }
        items += "✏️ Перейменувати" to {
            askMapName(n) { to -> toast(if (store.rename(n, to)) "Перейменовано" else "Не вийшло: така назва вже є") }
        }
        items += "📤 Поділитися" to { store.fileOf(n)?.let { share(it) } }
        items += "🗑️ Видалити" to {
            AlertDialog.Builder(this).setTitle("Видалити «$n»?").setMessage("Файл зникне назавжди.")
                .setPositiveButton("Видалити") { _, _ -> toast(if (store.delete(n)) "Видалено" else "Не вдалось видалити") }
                .setNegativeButton("Ні", null).show()
        }
        choose("🗺️ $n", items.map { it.first }) { items[it].second() }
    }

    private fun askMapName(start: String, done: (String) -> Unit) = askText("Назва карти", start) {
        val s = MapStore.safe(it)
        if (s.isEmpty()) toast("Назва: літери, цифри, пробіл") else done(s)
    }

    private fun askChanges(title: String, done: () -> Unit) {
        val empty = tracker.markers.isEmpty() && tracker.points.isEmpty() && tracker.loop.isEmpty()
        if (!store.changed || empty) return done()
        AlertDialog.Builder(this).setTitle(title)
            .setMessage("Теперішня карта має зміни, яких нема у файлі. Вони пропадуть.")
            .setPositiveButton("Так") { _, _ -> done() }.setNegativeButton("Ні, спершу збережу", null).show()
    }

    private fun writeMap(n: String) {
        try {
            val f = store.write(n, tracker)
            toast("Записано: ${f.folder.title}/${f.name}" + if (store.folderLost) ". Вибрана папка недоступна!" else "")
        } catch (e: IOException) {
            toast(e.message ?: "Не вдалось записати")
        }
    }

    private fun openMap(n: String, text: String?) {
        if (text == null || !store.open(n, text, tracker)) {
            toast("Файл не читається або це не карта")
            return
        }
        mapOpened(when {
            store.grid.isFile -> "Карта «$n». Поводь камерою по стінах, я впізнаю кімнату"
            tracker.markers.isEmpty() -> "У цій карті нема ні міток, ні сітки, тому точки прив'язати нема до чого"
            else -> "Карта «$n». Покажи камері будь-яку мітку з неї"
        })
    }

    private fun mapOpened(message: String) {
        markerSide = store.markerMm / 1000.0
        startMap()
        seen.clear()
        target = null
        lastTask = null
        refreshRoute()
        refreshWords()
        loadGrid()
        showToggles()
        toast(message)
    }

    private fun importMap(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            val n = MapStore.safe((uri.lastPathSegment ?: "").substringAfterLast('/').substringAfterLast(':').removeSuffix(".json"))
            askChanges("Відкрити файл?") { openMap(n.ifEmpty { "Карта" }, text) }
        } catch (_: Exception) {
            toast("Файл не читається")
        }
    }

    private fun share(f: Saved) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", store.toShare(f))
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, f.name))
        } catch (_: Exception) {
            toast("Не вдалось поділитися. Файл лежить тут: ${f.folder.title}")
        }
    }

    // ==================== Голос ====================

    private fun refreshWords() {
        // розмова - і з іменем, і без: після відповіді можна питати далі, не повторюючи імені
        val talk = Talk.phrases(voice.own)
        voice.setPhrases(Commands.grammar(voice.names, voice.needName, tracker.points.map { it.name }) + talk.map { "${voice.names[0]} $it" } + talk)
    }

    private fun listenNow() {
        refreshWords()
        voice.startListening()?.let { toast(it) }
        showToggles()
    }

    private fun setListening(on: Boolean) {
        voice.listen = on
        if (on && voice.engine == null) {
            chooseEngine()
            return
        }
        if (!on) {
            voice.stopListening()
            showToggles()
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) askMicrophone.launch(Manifest.permission.RECORD_AUDIO) else listenNow()
    }

    /** Чим розпізнавати мову. Google точніший, але чує все, що сказано, тому вибирає людина. */
    private fun chooseEngine() {
        val all = Voice.Engine.values()
        AlertDialog.Builder(this).setTitle("Чим розпізнавати голос?")
            .setItems(all.map { it.title }.toTypedArray()) { _, i ->
                voice.stopListening()
                voice.engine = all[i]
                engineButton?.text = "🧠 ${engineName()}"
                if (all[i] == Voice.Engine.GOOGLE_OFFLINE) AlertDialog.Builder(this).setTitle("Українська без інтернету")
                    .setMessage("Один раз завантаж мову: програма Google → твоє фото → Налаштування → Голос → Розпізнавання мовлення офлайн → Українська. Назви пунктів можуть трохи відрізнятись.")
                    .setPositiveButton("Добре", null).show()
                if (voice.listen) setListening(true)
                showToggles()
            }
            .setOnCancelListener { if (voice.engine == null) voice.listen = false }
            .show()
    }

    private fun engineName() = when (voice.engine) {
        Voice.Engine.GOOGLE -> "Розпізнає Google через інтернет"
        Voice.Engine.GOOGLE_OFFLINE -> "Розпізнає Google без інтернету"
        Voice.Engine.VOSK -> "Розпізнає Vosk без інтернету"
        null -> "Вибрати, чим розпізнавати"
    }

    private fun showVoice() {
        val box = panel()
        val heard = small(if (voice.engine == null) "Вибери, чим розпізнавати голос. Google розуміє українську набагато краще за Vosk." else if (!voice.canListen) "Щоб робот розумів слова без інтернету, один раз завантаж модель мови." else if (voice.listening) "Слухаю. Скажи: «${voice.name}, привіт»" else "Не слухаю")
        heardLabel = heard
        box.addView(heard)
        // смужка рухається від голосу - отже, мікрофон чує
        box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }.also { levelBar = it })
        box.addView(small("Смужка рухається, коли мікрофон чує голос."))
        engineButton = MaterialButton(this).apply {
            text = "🧠 ${engineName()}"
            isAllCaps = false
            setOnClickListener { chooseEngine() }
        }.also { box.addView(it) }
        box.addView(check("🎤 Слухати команди", voice.listen) { setListening(it) })
        box.addView(check("🔊 Відповідати голосом", voice.answer) { voice.answer = it })
        box.addView(check("Слухати без імені (частіше помиляється)", !voice.needName) {
            voice.needName = !it
            refreshWords()
        })
        box.addView(check("🔒 Замок: лише «Стоп»", voice.locked) {
            voice.locked = it
            showToggles()
        })
        val name = text(box, "Ім'я робота, одне слово", voice.name)
        val alias = text(box, "Ще як чується ім'я, через кому (можна порожньо)", voice.alias)
        slider(box, "Швидкість мови", 50, 200, voice.rate) { voice.rate = it }
        slider(box, "Висота голосу", 50, 200, voice.pitch) { voice.pitch = it }
        slider(box, "Гучність голосу", 10, 100, voice.volume) { voice.volume = it }
        fun button(title: String, action: () -> Unit) = MaterialButton(this).apply {
            text = title
            isAllCaps = false
            setOnClickListener { action() }
        }.also { box.addView(it) }

        fun keepNames() {
            val n = Commands.clean(name.text.toString())
            if (n.isEmpty() || n.contains(' ')) toast("Ім'я має бути одним словом українською")
            else voice.name = name.text.toString().trim().replaceFirstChar { it.uppercase() }
            voice.alias = alias.text.toString().trim()
            refreshWords()
        }
        button("🔊 Перевірити голос") {
            keepNames()
            if (!voice.answer) toast("Увімкни «Відповідати голосом»")
            voice.openMouth()
            voice.say("Привіт. Я ${name.text}. Чую тебе добре.")
            ticker.postDelayed({ if (!voice.canSpeak) askUkrainianVoice() }, 1500)
        }
        voiceKind = button(whoText()) { chooseVoice() }
        button("📋 Список команд") { showCommands() }
        button("💬 Свої запитання й відповіді") { showOwn() }
        box.addView(check("Vosk: писати будь-які слова, не лише команди (для перевірки)", voice.anyWords) {
            voice.anyWords = it
            if (voice.engine == Voice.Engine.VOSK && voice.listening) {
                voice.stopListening()
                listenNow()
            }
        })
        modelButton = button(if (voice.hasModel) "⬇️ Завантажити модель Vosk заново" else "⬇️ Завантажити модель Vosk") {
            choose("Яку модель?", voice.kinds.map { it.title }) { voice.download(voice.kinds[it]) }
        }
        AlertDialog.Builder(this).setTitle("🎤 Голос").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Готово", null)
            .setOnDismissListener {
                heardLabel = null
                modelButton = null
                levelBar = null
                engineButton = null
                voiceKind = null
                keepNames()
            }.show()
        if (voice.engine == null) chooseEngine()
    }

    private fun whoText() = "🗣️ Говорить: " + (voice.who?.title ?: "📱 голос телефона")

    /** Яким голосом робот відповідає. Один файл на три голоси, далі працює без інтернету. */
    private fun chooseVoice() {
        val all = RobotVoice.Who.values()
        val items = ArrayList<Pair<String, () -> Unit>>()
        fun take(w: RobotVoice.Who?) {
            voice.who = w
            if (!voice.answer) toast("Увімкни «Відповідати голосом»")
            voice.say("Привіт. Я ${voice.name}. Тепер говорю так. Поїхали до точки кухня?")
            voiceKind?.text = whoText()
            heardLabel?.text = if (w == null) "Голос телефона" else "${w.title}. Перший раз голос вмикається кілька секунд"
        }
        items += "📱 Голос телефона" to { take(null) }
        for (w in all) items += (w.title + if (voice.hasVoices) "" else "  ⬇️") to {
            if (voice.hasVoices) take(w)
            else if (voice.downloading) toast("Ще завантажую...")
            else AlertDialog.Builder(this).setTitle("Завантажити голоси?")
                .setMessage("${RobotVoice.MEGABYTES} МБ, один раз. Лада, Микита й Тетяна будуть усі відразу і працюватимуть без інтернету. Краще через Wi-Fi.")
                .setPositiveButton("Завантажити") { _, _ ->
                    voice.downloadVoices { problem -> if (isFinishing || isDestroyed) Unit else if (problem == null) take(w) else toast(problem) }
                }.setNegativeButton("Не зараз", null).show()
        }
        if (voice.hasVoices) items += "🗑️ Видалити завантажені голоси" to {
            voice.deleteVoices()
            voiceKind?.text = whoText()
            toast("Видалено")
        }
        choose("🗣️ Яким голосом говорити? Торкнись, щоб почути", items.map { it.first }) { items[it].second() }
    }

    private fun askUkrainianVoice() {
        AlertDialog.Builder(this).setTitle("Нема українського голосу")
            .setMessage("Постав «Синтез мовлення Google» і завантаж у ньому українську. Після цього поверни робота на цей екран.")
            .setPositiveButton("Налаштування мовлення") { _, _ ->
                try {
                    startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                } catch (_: Exception) {
                    toast("Налаштування телефона → Мова → Синтез мовлення")
                }
            }.setNegativeButton("Пізніше", null).show()
    }

    private fun showCommands() {
        val text = Commands.TABLE.groupBy { it.group }.entries.joinToString("\n\n") { (g, rows) ->
            g.uppercase() + "\n" + rows.joinToString("\n") { "• " + it.say.replace("Робот", voice.name) }
        }
        AlertDialog.Builder(this).setTitle("Голосові команди").setMessage(text).setPositiveButton("Добре", null).show()
    }

    /** Чого робота навчила людина: запитання і що на нього казати. */
    private fun showOwn() {
        val all = voice.own
        choose("💬 Свої запитання", listOf("➕ Додати") + all.map { (q, a) -> "$q → $a" }) { i ->
            if (i == 0) editOwn(-1) else editOwn(i - 1)
        }
    }

    private fun editOwn(i: Int) {
        val all = voice.own
        val box = panel()
        val q = text(box, "Запитання або фраза", all.getOrNull(i)?.first ?: "")
        val a = text(box, "Що відповісти", all.getOrNull(i)?.second ?: "")
        box.addView(small("Слова «стоп» і «стій» у відповіді робот пропустить: інакше зупинив би сам себе. Їхати такими фразами він не може."))
        val window = AlertDialog.Builder(this).setTitle(if (i < 0) "Нове запитання" else "Змінити").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Записати") { _, _ ->
                val ask = q.text.toString().trim()
                val say = a.text.toString().trim()
                if (Commands.clean(ask).isBlank() || say.isEmpty()) toast("Напиши і запитання, і відповідь українською")
                else if (Commands.parse("${voice.names[0]} $ask", voice.names, true, tracker.points.map { it.name }) != null) toast("Це вже команда для їзди чи налаштувань. Вибери інші слова")
                else {
                    voice.own = if (i < 0) all + (ask to say) else all.mapIndexed { k, o -> if (k == i) ask to say else o }
                    refreshWords()
                    toast("Записано. Спитай: «${voice.name}, $ask»")
                }
            }.setNegativeButton("Закрити", null)
        if (i >= 0) window.setNeutralButton("Видалити") { _, _ ->
            voice.own = all.filterIndexed { k, _ -> k != i }
            refreshWords()
        }
        window.show()
    }

    /** Що робот знає про себе просто зараз: звідси беруться чесні відповіді. */
    private fun talkState(): Talk.State {
        val c = java.util.Calendar.getInstance()
        val power = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val now = SystemClock.elapsedRealtime()
        val sees = ArrayList<String>()
        seen.values.filter { now - it.ms < 1500 }.minByOrNull { it.distance }?.let { m ->
            sees += "У кадрі ${tracker.markers[m.id]?.name?.replaceFirstChar { it.lowercase() } ?: "мітка ${m.id}"}, до неї ${Commands.meters(m.distance)}."
        }
        if (parkOn && now - obstacleMs < 1500) obstacle?.let { sees += "Попереду щось стоїть, ${Commands.meters(it)}." }
        return Talk.State(
            name = voice.name, hour = c.get(java.util.Calendar.HOUR_OF_DAY), minute = c.get(java.util.Calendar.MINUTE),
            day = DAYS[c.get(java.util.Calendar.DAY_OF_WEEK) - 1], date = "${c.get(java.util.Calendar.DAY_OF_MONTH)} ${MONTHS[c.get(java.util.Calendar.MONTH)]}",
            battery = power.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY), charging = power.isCharging,
            driving = if (pilot.active) tripTitle else "", motors = Board.motors, online = Board.online, points = tracker.points.map { it.name },
            trips = if (parkPrefs.getInt("tripDay", 0) == today()) parkPrefs.getInt("trips", 0) else 0,
            lastTrip = if (parkPrefs.getInt("tripDay", 0) == today()) parkPrefs.getString("lastTrip", "") ?: "" else "",
            lastAlarm = alarms.log.firstOrNull()?.code?.text ?: "",
            floorM2 = mesh?.areas?.get(Scan.Kind.FLOOR.ordinal) ?: 0.0, speed = Commands.speed(pilot.maxSpeed), sees = sees.joinToString(" ")
        )
    }

    private fun today() = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.YEAR) * 1000 + it.get(java.util.Calendar.DAY_OF_YEAR) }

    private fun countTrip(message: String) {
        val n = if (parkPrefs.getInt("tripDay", 0) == today()) parkPrefs.getInt("trips", 0) else 0
        parkPrefs.edit().putInt("tripDay", today()).putInt("trips", n + 1).putString("lastTrip", message.removePrefix("Стоп: ").removePrefix("Стоп. ").trimEnd('.').replaceFirstChar { it.lowercase() }).apply()
    }

    /** Розмова. true - відповів. Мотори звідси не рухаються. */
    private fun chat(all: List<String>, now: Long): Boolean {
        val called = all.any { s -> Commands.clean(s).split(" ").any { Commands.isName(it, voice.names) } }
        if (!called && voice.needName && now > talkUntil) return false
        val state = talkState()
        val reply = all.firstNotNullOfOrNull { Talk.answer(it, voice.names, state, voice.own, dice, lastAnswer) }
            ?: if (called && voice.engine != Voice.Engine.VOSK) Talk.UNKNOWN[dice.nextInt(Talk.UNKNOWN.size)] else return false
        lastAnswer = reply
        answer(reply)
        // ще трохи слухає без імені: рахуємо від кінця відповіді
        talkUntil = now + 9000 + reply.length * 75L
        return true
    }

    private fun onVoiceStop() {
        question = null
        endNaming()
        stopDriving("Зупинено голосом")
        voice.say("Стою.")
    }

    private fun endNaming() {
        naming = false
        voice.freeSpeech = false
    }

    private fun answer(s: String) {
        say("🔊 $s" + if (voice.answer && !voice.canSpeak) "\n(вголос не кажу: нема українського голосу, 🎤 → Перевірити голос)" else "")
        voice.say(s)
    }

    private fun onHeard(all: List<String>) {
        // Google дає кілька варіантів: беремо перший, який схожий на команду
        val points = tracker.points.map { it.name }
        val said = all.firstOrNull { Commands.parse(it, voice.names, voice.needName, points) != null } ?: all[0]
        heardLabel?.text = "Чую: $said"
        val now = SystemClock.elapsedRealtime()
        pace.wake(now)
        if (naming) {
            val timely = now < namingUntil
            endNaming()
            if (timely) {
                nameByVoice(said)
                return
            }
        }
        val h = Commands.parse(said, voice.names, voice.needName, tracker.points.map { it.name })
        if (h == null) {
            if (!voice.locked && chat(all, now)) return
            // показуємо почуте, щоб було видно: мікрофон працює, не підійшли слова
            val words = Commands.clean(said.replace("[unk]", ""))
            if (words.isNotEmpty()) say("👂 Чую: «$words». " + if (voice.needName && words.split(" ").none { Commands.isName(it, voice.names) }) "Почни з імені: ${voice.name}" else "Такої команди не знаю")
            return
        }
        if (voice.locked && h.ask != Ask.UNLOCK) return        // СТОП сюди не потрапляє, він окремо
        val q = question.takeIf { now < questionUntil }
        question = null
        if (h.ask == Ask.YES) {
            q?.invoke()
            return
        }
        if (h.ask == Ask.NO) {
            if (q != null) answer("Добре, не буду.")
            return
        }
        beeper.heard()
        say("🎤 $said")
        obey(h)
    }

    private fun nameByVoice(said: String) {
        val name = Commands.clean(said).split(" ").filterNot { Commands.isName(it, voice.names) }.take(2).joinToString(" ").replaceFirstChar { it.uppercase() }
        if (name.isEmpty() || !tracker.located) {
            answer("Не розчув назву. Точку не записано.")
            return
        }
        if (tracker.points.any { it.name.equals(name, true) }) {
            answer("Точка $name уже є. Скажи іншу назву ще раз.")
            return
        }
        val p = tracker.addPoint(name)
        store.save(tracker)
        refreshWords()
        if (running) takePhoto { keepPhoto(p, it) }
        answer("Точку $name записано.")
    }

    /** Їхати за голосом: якщо не можна - пояснюємо чому. */
    private fun byVoice(reply: String, action: () -> Unit) {
        // без робота команди теж можна перевіряти: кажемо, що зрозуміли
        if (!Board.online) {
            answer("Зрозумів: ${reply.replaceFirstChar { it.lowercase() }} Але плата не підключена, тому лишаюсь на місці.")
            return
        }
        val why = whyNotDrive()
        if (why != null) {
            answer(why.replace("👣 ", "").replace("▶️ ", "").replace(" 📷", " камеру"))
            return
        }
        if (pilot.active) pilot.stop("")
        answer(reply)
        action()
    }

    private fun lapsSpoken(n: Int) = when (n) {
        0 -> "без зупинки"
        1 -> "одне коло"
        2 -> "два кола"
        3 -> "три кола"
        4 -> "чотири кола"
        else -> "$n кіл"
    }

    private fun obey(h: Heard) {
        val here = tracker.position
        when (h.ask) {
            Ask.STOP -> onVoiceStop()
            Ask.YES, Ask.NO -> {}
            Ask.RESUME -> lastTask?.let { t -> byVoice("Продовжую.") { start("продовження", true, t) } } ?: answer("Нема що продовжувати.")
            Ask.CANCEL -> {
                if (pilot.active) stopDriving("Скасовано")
                lastTask = null
                target = null
                answer("Скасовано.")
            }
            Ask.FORWARD -> byVoice("Їду вперед на один метр.") { driveMeter() }
            Ask.BACK -> byVoice("Їду назад на один метр. Ззаду я не бачу.") { start("назад", false) { pilot.back(1.0, it) } }
            Ask.LEFT -> byVoice("Повертаю ліворуч.") { start("ліворуч", false) { pilot.turnBy(Math.PI / 2, it) } }
            Ask.RIGHT -> byVoice("Повертаю праворуч.") { start("праворуч", false) { pilot.turnBy(-Math.PI / 2, it) } }
            Ask.AROUND -> byVoice("Розвертаюсь.") { start("розворот", false) { pilot.turnBy(Math.PI, it) } }
            Ask.TURN_CLOCK -> byVoice("Повертаюсь ${Commands.clock(Commands.hourTurn(h.number))}.") {
                start("на ${h.number} год", false) { pilot.turnBy(Commands.hourTurn(h.number), it) }
            }
            Ask.TURN_NORTH -> tracker.north?.let { n -> byVoice("Повертаюсь на північ.") { start("на північ", false) { pilot.turnTo(n, it) } } }
                ?: answer("Не знаю, де північ. Спрямуй камеру на північ і скажи: запам'ятай північ.")
            Ask.SLOWER, Ask.FASTER -> {
                pilot.maxSpeed = (pilot.maxSpeed * if (h.ask == Ask.FASTER) 1.4 else 1 / 1.4).coerceIn(14.0, 55.0)
                store.savePilot(pilot)
                answer("Швидкість ${Commands.speed(pilot.maxSpeed)}.")
            }
            Ask.GO, Ask.GO_BASE -> {
                val p = tracker.points.firstOrNull { it.name.equals(if (h.ask == Ask.GO_BASE) "База" else h.point, true) }
                if (p == null) answer(if (h.ask == Ask.GO_BASE) "Точки база ще нема." else "Такої точки не знаю.")
                else if (misfit) answer(STRANGE)
                else byVoice("Їду до точки ${Commands.aloud(p.name)}. ${Commands.meters(here.floorDistance(p.pos)).replaceFirstChar { it.uppercase() }}.") { driveTo(p) }
            }
            Ask.SAVE_POINT -> if (!tracker.located || !running) answer("Спершу маю зрозуміти, де я.") else {
                answer("Як її назвати?")
                naming = true
                namingUntil = SystemClock.elapsedRealtime() + 12_000
                voice.freeSpeech = true
            }
            Ask.DELETE_POINT -> {
                val p = tracker.points.firstOrNull { it.name == h.point }
                if (p == null) answer("Такої точки не знаю.") else {
                    answer("Видалити точку ${Commands.aloud(p.name)}? Скажи так або ні.")
                    question = {
                        tracker.points.remove(p)
                        if (target === p) target = null
                        store.save(tracker)
                        refreshWords()
                        answer("Точку видалено.")
                    }
                    questionUntil = SystemClock.elapsedRealtime() + 12_000
                }
            }
            Ask.LIST_POINTS -> answer(if (tracker.points.isEmpty()) "Точок ще нема." else "Є точки: ${tracker.points.joinToString(", ") { Commands.aloud(it.name) }}.")
            Ask.WHERE_POINT -> {
                val p = tracker.points.firstOrNull { it.name == h.point }
                if (p == null || !tracker.located) answer("Не знаю, де я, тому не підкажу.") else {
                    val g = tracker.guideTo(p.pos)
                    answer("${Commands.aloud(p.name).replaceFirstChar { it.uppercase() }} ${Commands.clock(g.turn)}, ${Commands.meters(g.distance)}.")
                }
            }
            Ask.LOOP -> {
                val side = h.clockwise ?: clockwise
                if (Loop.of(tracker.loop, side) == null) answer("Периметр ще не намальований.")
                else if (misfit) answer(STRANGE)
                else byVoice("Їду по периметру${if (h.clockwise == null) "" else if (side) " за годинником" else " проти годинника"}, ${lapsSpoken(h.number)}.") { driveLoop(side, h.number) }
            }
            Ask.LIST_MARKERS -> answer(if (tracker.markers.isEmpty()) "Міток ще нема." else "Є мітки: ${tracker.markers.values.joinToString(", ") { it.name }}.")
            Ask.WHAT_MARKER -> {
                val now = SystemClock.elapsedRealtime()
                val s = seen.values.filter { now - it.ms < 1500 }.minByOrNull { it.distance }
                answer(if (s == null) "Міток у кадрі не бачу." else "Це ${tracker.markers[s.id]?.name ?: if (isProbe(s.id)) "мітка-щуп" else "нова мітка ${s.id}"}, до неї ${Commands.meters(s.distance)}.")
            }
            Ask.PARK_ON, Ask.PARK_OFF -> {
                setPark(h.ask == Ask.PARK_ON)
                answer(if (parkOn) "Парктронік увімкнено." else "Парктронік вимкнено.")
            }
            Ask.AHEAD -> answer(
                when {
                    !parkOn -> "Спершу увімкни парктронік."
                    !hasDepth -> "Цей телефон не міряє відстань камерою."
                    obstacle != null && SystemClock.elapsedRealtime() - obstacleMs < 1500 -> "Попереду перешкода, ${Commands.meters(obstacle ?: 0.0)}."
                    else -> "Перешкод не бачу, але можу помилятись."
                }
            )
            Ask.WHERE_AM_I -> {
                val p = tracker.points.minByOrNull { it.pos.floorDistance(here) }
                answer(
                    when {
                        !tracker.located || lens != null -> if (sense.ready) "Ще не знаю. Покажи мені стіни кімнати." else "Ще не знаю. Покажи мені мітку."
                        misfit -> STRANGE
                        p == null -> "Я на карті, але точок ще нема."
                        p.pos.floorDistance(here) < 0.4 -> "Я на точці ${Commands.aloud(p.name)}."
                        else -> "Я за ${Commands.meters(p.pos.floorDistance(here))} від точки ${Commands.aloud(p.name)}."
                    }
                )
            }
            Ask.BATTERY -> {
                val b = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                answer("Заряд телефона ${Commands.percent(b)}.")
            }
            Ask.WHAT_HAPPENED -> answer(alarms.log.firstOrNull()?.let { "Останнє попередження: ${it.code.text}." } ?: "Попереджень не було.")
            Ask.SAVE_NORTH -> if (!tracker.located) answer("Спершу маю зрозуміти, де я.") else {
                tracker.north = tracker.heading
                store.save(tracker)
                answer("Північ запам'ятав.")
            }
            Ask.WHERE_NORTH -> answer(tracker.north?.let { "Північ ${Commands.clock(wrapAngle(it - tracker.heading))}." } ?: "Не знаю. Спрямуй камеру на північ і скажи: запам'ятай північ.")
            Ask.LOCK -> {
                voice.locked = true
                showToggles()
                answer("Команди заблоковано.")
            }
            Ask.UNLOCK -> {
                voice.locked = false
                showToggles()
                answer("Команди розблоковано.")
            }
            Ask.MOTORS -> answer("Мотори голосом не вмикаю. Постав мене рівно і торкнись кнопки Нога.")
            Ask.HELLO -> {
                answer(listOf("Чую.", "Так, я тут.", "Слухаю.", "Привіт! Чим допомогти?").filter { it != lastAnswer }.let { it[dice.nextInt(it.size)] }.also { lastAnswer = it })
                talkUntil = SystemClock.elapsedRealtime() + 10_000
            }
            Ask.HELP -> answer("Кажи: вперед, назад, їдь до точки, периметр, де ти. А ще можна просто поговорити: що нового, розкажи анекдот, котра година.")
        }
    }

    // ==================== Запуск і зупинка камери ====================

    override fun onResume() {
        super.onResume()
        ticker.removeCallbacks(tick)
        ticker.post(tick)
        ticker.removeCallbacks(frames)
        ticker.post(frames)
        pace.wake(SystemClock.elapsedRealtime())
        val l = lens
        if (l != null) wide.open(l) else startAr()
        if (voice.listen && voice.engine != null && voice.canListen &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) listenNow()
        if (voice.answer) voice.openMouth()
    }

    private fun startAr() {
        if (running || session == null && !createSession()) return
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
        looks.clear()
        if (tour != null) {
            endTour()
            closeEditor()
        }
        tracker.forgetSights()
        tracker.doubt()                                      // поки екран був закритий, телефон могли перенести
        anchors = emptyList()
        worker.execute { sense.reset() }
        obstacles.reset()
        surface.onResume()
    }

    private fun stopAr() {
        if (!running) return
        // спершу зупиняємо малювання: воно звертається до сесії
        surface.onPause()
        session?.pause()
        running = false
    }

    override fun onPause() {
        super.onPause()
        if (pilot.active) finishTrip("Екран закрито")
        if (scanning) finishScan()
        if (tracker.refined) {
            store.save(tracker)
            tracker.refined = false
        }
        photoWanted = null
        cornerWanted = null
        driver.release()
        Board.release()
        ticker.removeCallbacks(tick)
        ticker.removeCallbacks(frames)
        voice.stopListening()
        endNaming()
        wide.close()                                         // який об'єктив вибрано, пам'ятає lens
        stopAr()
    }

    override fun onDestroy() {
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        ticker.removeCallbacks(growWalls)
        worker.shutdown()
        beeper.close()
        voice.close()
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
                setPlaneFindingMode(Config.PlaneFindingMode.HORIZONTAL)     // щоб знайти підлогу
                setLightEstimationMode(Config.LightEstimationMode.DISABLED)
                hasDepth = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                if (hasDepth) setDepthMode(Config.DepthMode.AUTOMATIC)
            })
            parkPrefs.edit().putBoolean("depth", hasDepth).apply()
            if (!hasDepth && !tracker.located && tracker.markers.isEmpty() && tracker.corners.isEmpty()) {
                tracker.startSession()
                gridLoose = true
            }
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
        gridPicture.create()
        glReady = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewWidth = width
        viewHeight = height
        displayChanged = true
    }

    /** drawn - цей кадр показано на екрані, тож лінії й точки малюємо саме під нього. */
    private class Shot(val world: Vec, val direction: Double, val eye: RoomOverlay.Eye, val drawn: Boolean, val fit: Fit)

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        look(true)
    }

    /** Бере свіжий кадр камери: рахує місце, шукає мітки й перешкоди; draw - ще й малює його. */
    private fun look(draw: Boolean) {
        val s = session ?: return
        if (!running) return
        try {
            if (displayChanged) {
                displayChanged = false
                @Suppress("DEPRECATION")
                s.setDisplayGeometry(windowManager.defaultDisplay.rotation, viewWidth, viewHeight)
            }
            s.setCameraTextureName(picture.texture)
            val frame = s.update()
            val around = orbit
            if (draw) {
                if (around != null) {
                    picture.skip(frame)
                    drawRoom3d(around)
                } else picture.draw(frame)
            } else picture.skip(frame)

            val camera = frame.camera
            if (camera.trackingState != TrackingState.TRACKING) {
                val why = camera.trackingFailureReason
                post { onLost(why) }
                return
            }
            val view = FloatArray(16)
            val projection = FloatArray(16)
            val both = FloatArray(16)
            val inverse = FloatArray(16)
            camera.getViewMatrix(view, 0)
            camera.getProjectionMatrix(projection, 0, 0.05f, 100f)
            Matrix.multiplyMM(both, 0, projection, 0, view, 0)
            Matrix.invertM(inverse, 0, both, 0)

            val pose = camera.displayOrientedPose
            val back = pose.zAxis
            val up = pose.yAxis
            // дивимось майже прямо в підлогу чи стелю - напрямок показує верх екрана
            val forward = if (abs(back[1]) < 0.9f) Vec(-back[0].toDouble(), 0.0, -back[2].toDouble())
            else Vec(up[0].toDouble(), 0.0, up[2].toDouble()) * (if (back[1] > 0) 1.0 else -1.0)
            if (draw && around == null && (gridOnVideo || scanning) && gridFits) mesh?.let { m ->
                val onMap = FloatArray(16)
                val moved = FloatArray(16)
                Matrix.multiplyMM(moved, 0, mapToWorld, 0, matrixOf(fitShown), 0)
                Matrix.multiplyMM(onMap, 0, both, 0, moved, 0)
                gridPicture.draw(m, onMap, gridAlpha)
            }
            val now = SystemClock.elapsedRealtime()
            adapting = adapt && !scanning && around == null && gridFits && (gridOnVideo || overlay.edit == Edit.LINES) && linesNow.isNotEmpty()
            val fit = if (draw) glide(now) else fitShown
            val eye = RoomOverlay.Eye(both, inverse, 1.0 / projection[0], 1.0 / projection[5], asin(-back[1].toDouble().coerceIn(-1.0, 1.0)))
            val shot = Shot(Vec(pose.tx().toDouble(), pose.ty().toDouble(), pose.tz().toDouble()), forward.azimuth, eye, draw, fit)
            post(draw) { onShot(shot) }

            photoWanted?.let { done -> if (snap(frame, done)) photoWanted = null }
            cornerWanted?.let { done -> if (snapCorner(frame, done)) cornerWanted = null }
            if (scanning && now - lastFacesMs >= meshPauseMs) {
                lastFacesMs = now
                collectFaces(s)
            }
            if (scanning && !hasDepth && now - lastDepthMs >= DEPTH_EVERY_MS) {
                lastDepthMs = now
                collectDots(frame, forward)
            }
            if (now - lastFloorMs >= FLOOR_EVERY_MS) {
                lastFloorMs = now
                findFloor(s, pose.ty())
            }
            if (openCvReady && now - lastDetectMs >= (if (lassoAim != null) 30 else DETECT_EVERY_MS) && detecting.compareAndSet(false, true)) {
                lastDetectMs = now
                if (!startDetection(frame, now)) detecting.set(false)
            }
            val sensing = sense.ready && !scanning && now - lastSenseMs >= if (provenNow) SENSE_EVERY_MS else DEPTH_EVERY_MS
            if ((parkOn || scanning || adapting || sensing) && hasDepth && now - lastDepthMs >= DEPTH_EVERY_MS && measuring.compareAndSet(false, true)) {
                lastDepthMs = now
                if (!startDepth(frame, forward, now, sensing)) measuring.set(false)
            }
        } catch (_: CameraNotAvailableException) {
            runOnUiThread { status.text = "Камера недоступна. Відкрий цей екран ще раз" }
        } catch (_: Exception) {
            // один зіпсований кадр не повинен закривати застосунок
        }
    }

    private fun matrixOf(f: Fit) = FloatArray(16).also { m ->
        m[0] = cos(f.turn).toFloat()
        m[2] = -sin(f.turn).toFloat()
        m[5] = 1f
        m[8] = sin(f.turn).toFloat()
        m[10] = cos(f.turn).toFloat()
        m[12] = f.x.toFloat()
        m[14] = f.z.toFloat()
        m[15] = 1f
    }

    /** Сітка на темному тлі, вигляд з боку; накладка малює на ній точки й робота. */
    private fun drawRoom3d(o: Orbit) {
        GLES20.glClearColor(0.06f, 0.06f, 0.08f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val m = mesh ?: return
        val c = m.center
        val view = FloatArray(16)
        val projection = FloatArray(16)
        val onMap = FloatArray(16)
        val eyeAt = c + Vec(cos(o.lift) * sin(o.turn), sin(o.lift), cos(o.lift) * cos(o.turn)) * o.far
        Matrix.setLookAtM(
            view, 0, eyeAt.x.toFloat(), eyeAt.y.toFloat(), eyeAt.z.toFloat(),
            c.x.toFloat(), c.y.toFloat(), c.z.toFloat(), 0f, 1f, 0f
        )
        Matrix.perspectiveM(projection, 0, 50f, viewWidth.toFloat() / viewHeight, 0.1f, 100f)
        Matrix.multiplyMM(onMap, 0, projection, 0, view, 0)
        gridPicture.draw(m, onMap, 1f, eyeAt)
        // накладка рахує у світі ARCore, тож переводимо
        val worldToMap = FloatArray(16)
        val world = FloatArray(16)
        val inverse = FloatArray(16)
        Matrix.invertM(worldToMap, 0, mapToWorld, 0)
        Matrix.multiplyMM(world, 0, onMap, 0, worldToMap, 0)
        Matrix.invertM(inverse, 0, world, 0)
        val eye = RoomOverlay.Eye(world, inverse, 1.0, 1.0, 0.0)
        runOnUiThread { if (orbit != null && !isFinishing) overlay.show(tracker, target, emptyList(), eye) }
    }

    /** Підлога й стіни, які ARCore впізнав як рівні поверхні. */
    private fun collectFaces(s: Session) {
        val frame = frameOfMap
        val found = s.getAllTrackables(Plane::class.java).filter {
            it.trackingState == TrackingState.TRACKING && it.subsumedBy == null && it.type != Plane.Type.HORIZONTAL_DOWNWARD_FACING
        }.mapNotNull { p ->
            val edge = p.polygon
            edge.rewind()
            val points = ArrayList<Vec>()
            while (edge.remaining() >= 2) {
                val at = p.centerPose.transformPoint(floatArrayOf(edge.get(), 0f, edge.get()))
                points += frame.toMap(Vec(at[0].toDouble(), at[1].toDouble(), at[2].toDouble()))
            }
            val n = p.centerPose.yAxis
            if (points.size < 3) null
            else Scan.Face(
                p.type == Plane.Type.VERTICAL,
                frame.turn(Vec(n[0].toDouble(), n[1].toDouble(), n[2].toDouble())), points
            )
        }
        // попередня сітка ще рахується - не збираємо чергу
        if (!meshing.compareAndSet(false, true)) return
        worker.execute {
            try {
                if (scanning) {
                    val began = SystemClock.elapsedRealtime()
                    scan.addFaces(found)
                    publishMesh()
                    // велика кімната рахується довше: лишаємо час на мітки
                    meshPauseMs = maxOf(1000L, (SystemClock.elapsedRealtime() - began) * 4)
                }
            } finally {
                meshing.set(false)
            }
        }
    }

    /** Телефон без карти глибини: збираємо окремі 3D-точки, за якими ARCore стежить. */
    private fun collectDots(frame: Frame, forward: Vec) {
        val at = frame.camera.pose
        val eye = Vec(at.tx().toDouble(), at.ty().toDouble(), at.tz().toDouble())
        if (!movedEnough(scanEye, eye, scanTurn, forward.azimuth)) return
        scanEye = eye
        scanTurn = forward.azimuth
        val ids = ArrayList<Int>()
        val places = ArrayList<Float>()
        frame.acquirePointCloud().use { cloud ->
            val p = cloud.points
            val n = cloud.ids
            p.rewind()
            n.rewind()
            while (n.hasRemaining() && p.remaining() >= 4) {
                val id = n.get()
                val x = p.get()
                val y = p.get()
                val z = p.get()
                if (p.get() < 0.3f) continue                 // ARCore сам не певен у цій точці
                ids += id
                places += x
                places += y
                places += z
            }
        }
        val toMap = frameOfMap
        worker.execute { if (scanning) scan.addDots(ids.toIntArray(), places.toFloatArray(), eye, toMap) }
    }

    /** Кадр камери як фото, повернуте так, як тримають телефон. */
    private fun snap(frame: Frame, done: (Bitmap) -> Unit): Boolean {
        val s = session ?: return false
        val raw = try {
            frame.acquireCameraImage().use { image ->
                val sensor = (getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(s.cameraConfig.cameraId)
                    .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                @Suppress("DEPRECATION")
                Photos.copy(image, (sensor - windowManager.defaultDisplay.rotation * 90 + 360) % 360)
            }
        } catch (_: NotYetAvailableException) {
            return false
        }
        worker.execute {
            try {
                val b = Photos.bitmap(raw)
                runOnUiThread { if (!isFinishing && !isDestroyed) done(b) }
            } catch (_: Exception) {
                runOnUiThread { toast("Фото не вийшло") }
            }
        }
        return true
    }

    /** Підлога - найнижча велика горизонтальна поверхня під телефоном: стіл і диван вищі. */
    private fun findFloor(s: Session, cameraY: Float) {
        val flat = s.getAllTrackables(Plane::class.java).filter {
            it.trackingState == TrackingState.TRACKING && it.type == Plane.Type.HORIZONTAL_UPWARD_FACING &&
                it.subsumedBy == null && it.extentX * it.extentZ > 0.2f && it.centerPose.ty() < cameraY - 0.2f
        }
        val biggest = flat.maxOfOrNull { it.extentX * it.extentZ } ?: return
        val y = flat.filter { it.extentX * it.extentZ > biggest * 0.2f }.minOf { it.centerPose.ty() }.toDouble()
        floorWorldY = y
        runOnUiThread { if (!isFinishing) tracker.onFloor(y) }
    }

    /** Не даємо головному потоку назбирати чергу кадрів: наступний - лише після попереднього. */
    private fun post(always: Boolean = false, action: () -> Unit) {
        if (!framePosted.compareAndSet(false, true) && !always) return
        runOnUiThread {
            framePosted.set(false)
            if (!isFinishing) action()
        }
    }

    private fun startDetection(frame: Frame, now: Long): Boolean {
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
            grey = Pixels.grey(Photos.layer(it.planes[0]), w, h)     // яскравість: кольори міткам не потрібні
        }
        val matrix = FloatArray(16)
        frame.camera.pose.toMatrix(matrix, 0)
        val k = frame.camera.imageIntrinsics
        val f = k.focalLength
        val c = k.principalPoint
        val side = markerSide
        val toMap = frameOfMap
        worker.execute {
            try {
                val pose = CameraPose(matrix)
                lassoAim?.let {
                    pullLasso(grey, Lens3.of(pose, toMap, f[0].toDouble(), f[1].toDouble(), c[0].toDouble(), c[1].toDouble(), w, h), it)
                    // поки ведуть ласо, мітки шукаємо рідше: палець не чекає
                    if (++lassoTurn % 5 != 0) return@execute
                }
                val mat = Mat(h, w, CvType.CV_8UC1)
                mat.put(0, 0, grey)
                val sights = finder.find(mat, f[0].toDouble(), f[1].toDouble(), c[0].toDouble(), c[1].toDouble(), side, pose.up)
                    .filter { it.error < 3 }
                    .map { MarkerFinder.toSight(it, pose, now) }
                lookForCorner(mat, Glass(w, h, f[0].toDouble(), f[1].toDouble(), c[0].toDouble(), c[1].toDouble()), pose, toMap, now)
                mat.release()
                if (sights.isNotEmpty()) runOnUiThread { if (!isFinishing) onSights(sights) }
                if ((adapting || fresh.isNotEmpty() && gridFits) && ++watchTurn % 2 == 0) {
                    followLines(grey, w, h, f[0].toDouble(), f[1].toDouble(), c[0].toDouble(), c[1].toDouble(), pose, toMap)
                }
            } catch (_: Exception) {
            } finally {
                detecting.set(false)
            }
        }
        return true
    }

    /** Потік worker: чи є в кадрі кут, який ми знаємо з фото. Раз на 10 секунд, а доки не прив'язались - частіше. */
    private fun lookForCorner(grey: Mat, g: Glass, pose: CameraPose, map: MapFrame, now: Long) {
        val left = tourLeft
        if (corners.ready == 0 || now - cornerMs < if (left != null) 600 else if (cornerOk && locatedNow && !misfit) 10_000 else 2_500) return
        val seat = Seat.of(pose)
        val known = locatedNow && !misfit
        val eye = map.toMap(seat.eye)
        val ahead = map.turn(seat.ahead)
        val high = if (floorWorldY.isNaN()) Double.NaN else (seat.eye.y - floorWorldY) * map.scale
        val seen = corners.find(grey, g, seat, high, map, known) { c ->
            val d = c.corner + Vec(0.0, 0.6, 0.0) - eye
            (left == null || c.name in left) && (!known || d.length < CornerPhoto.FAR && d.dot(ahead) > d.length * 0.55)
        }
        cornerMs = now
        if (seen != null) runOnUiThread { if (!isFinishing) onCorner(seen, seat, now) }
    }

    /** Карта глибини ARCore: скільки метрів до кожної точки кадру. */
    private fun startDepth(frame: Frame, forward: Vec, now: Long, sensing: Boolean): Boolean {
        val floor = floorWorldY
        val recording = scanning
        val watching = adapting
        if (floor.isNaN() && !recording && !watching) return false
        val w: Int
        val h: Int
        val depth: ShortArray
        val sure: ByteArray
        try {
            frame.acquireRawDepthImage16Bits().use { image ->
                if (image.timestamp == lastDepthStamp) return false        // ARCore ще не порахував нової
                lastDepthStamp = image.timestamp
                w = image.width
                h = image.height
                depth = ShortArray(w * h)
                val plane = image.planes[0]
                val b = plane.buffer.order(ByteOrder.nativeOrder())
                for (y in 0 until h) for (x in 0 until w) depth[y * w + x] = b.getShort(y * plane.rowStride + x * plane.pixelStride)
            }
            frame.acquireRawDepthConfidenceImage().use { image ->
                sure = ByteArray(w * h)
                val plane = image.planes[0]
                val b = plane.buffer
                for (y in 0 until h) for (x in 0 until w) sure[y * w + x] = b.get(y * plane.rowStride + x * plane.pixelStride)
            }
        } catch (_: NotYetAvailableException) {
            return false
        }
        val matrix = FloatArray(16)
        frame.camera.pose.toMatrix(matrix, 0)
        val k = frame.camera.textureIntrinsics
        val size = k.imageDimensions
        val kx = w.toDouble() / size[0]
        val ky = h.toDouble() / size[1]
        val f = k.focalLength
        val c = k.principalPoint
        val pose = CameraPose(matrix)
        val toMap = frameOfMap
        // той самий вид удруге нічого не додає, лише гріє телефон
        val here = pose.point(Vec(0.0, 0.0, 0.0))
        if (sensing) lastSenseMs = now
        val fresh = recording && movedEnough(scanEye, here, scanTurn, forward.azimuth)
        if (fresh) {
            scanEye = here
            scanTurn = forward.azimuth
        }
        worker.execute {
            try {
                if (recording) judge(depth, sure)
                if (watching) depthShot = DepthShot(Lens3.of(pose, toMap, f[0] * kx, f[1] * ky, c[0] * kx, c[1] * ky, w, h), depth, sure)
                if (fresh && scanning) {
                    scan.addDepth(w, h, depth, sure, f[0] * kx, f[1] * ky, c[0] * kx, c[1] * ky, pose, toMap)
                }
                if (sensing && !scanning && !floor.isNaN()) {
                    val marks = if (now - anchorsMs < 3000) anchors else emptyList()
                    sense.look(
                        w, h, depth, sure, f[0] * kx, f[1] * ky, c[0] * kx, c[1] * ky, pose, forward.azimuth, floor,
                        if (locatedNow) toMap else null, marks, now
                    )?.let { s -> runOnUiThread { if (!isFinishing) onRoom(s) } }
                }
                if (!parkOn || floor.isNaN()) return@execute
                val d = obstacles.look(w, h, depth, sure, f[0] * kx, f[1] * ky, c[0] * kx, c[1] * ky, pose, forward, floor)
                runOnUiThread {
                    obstacle = d
                    obstacleMs = now
                }
            } catch (_: Exception) {
            } finally {
                measuring.set(false)
            }
        }
        return true
    }

    /** Для порад: скільки точок знімка певні та чи не задалеко ми. */
    private fun judge(depth: ShortArray, sure: ByteArray) {
        var good = 0
        var all = 0
        var sum = 0.0
        for (i in depth.indices step 7) {
            all++
            if ((sure[i].toInt() and 0xFF) < Scan.SURE) continue
            good++
            sum += (depth[i].toInt() and 0xFFFF) / 1000.0
        }
        val share = good.toDouble() / maxOf(1, all)
        val far = if (good > 20) sum / good else 0.0
        runOnUiThread { coach.onDepth(share, far) }
    }

    // ==================== Головний потік ====================

    /** Кімнату звірено з картою: підправляємо місце. */
    private fun onRoom(s: RoomSense.Say) {
        if (scanning || !sense.ready) return
        likeness = s.score
        misfit = s.misfit
        val p = s.place
        if (p == null) {
            if (s.misfit) tracker.doubt()
            return
        }
        val first = !tracker.located
        val (far, angle) = tracker.gap(p)
        val big = !first && (far > 0.35 || angle > 0.2)
        if (big && pilot.active) {
            stopDriving("Зупинив: щойно уточнив, де я. Запусти їзду ще раз")
            voice.say("Я уточнив, де я. Запусти їзду ще раз.")
        }
        val proven = tracker.proven
        val moved = tracker.byRoom(p.turn, p.x, p.z, SystemClock.elapsedRealtime())
        rememberFrame()
        if (big || first) {
            worker.execute { watch.reset() }
            fitWanted = Fit()
            say(if (first) "Впізнав кімнату. Знаю, де я" else String.format(Locale.US, "Виправив місце за стінами: %.1f м, %.0f°", far, Math.toDegrees(angle)))
        }
        if (moved.isNotEmpty() || !proven) store.save(tracker)
        if (moved.isNotEmpty()) toast("Поправив на карті: " + moved.joinToString { it.name })
    }

    private fun onSights(sights: List<MarkerSight>) {
        for (s in sights) {
            seen[s.id] = s
            if (isProbe(s.id)) {
                // щуп ходить по кімнаті, тому до карти й до розрахунку місця його не пускаємо
                if (scanning) probeFinder.onSight(s, tracker.frame)?.let { p ->
                    probeCount++
                    beeper.go()
                    say("📌 $probeCount: " + (if (p.upright) "стіну" else "рівну поверхню") + " записано. Переставляй мітку далі")
                    worker.execute { if (scanning) scan.addProbe(p) }
                }
                continue
            }
            val added = tracker.onSight(s) ?: continue
            store.save(tracker)
            say("Записав нову мітку ${added.id}" + if (added.floor) " (на підлозі)" else " (на стіні)")
        }
        anchorsMs = SystemClock.elapsedRealtime()
        if (sense.ready && !tracker.proven) anchors = tracker.anchors(anchorsMs)
    }

    private fun say(s: String) {
        notice = s
        noticeUntil = SystemClock.elapsedRealtime() + 4000
    }

    private fun lostText(why: TrackingFailureReason): String {
        return when (why) {
            TrackingFailureReason.INSUFFICIENT_LIGHT -> "Темно. Увімкни світло"
            TrackingFailureReason.EXCESSIVE_MOTION -> "Надто швидко. Рухай телефон повільніше"
            TrackingFailureReason.INSUFFICIENT_FEATURES -> "Нема за що зачепитись. Покажи меблі чи кут кімнати, не голу стіну"
            TrackingFailureReason.CAMERA_UNAVAILABLE -> "Камера зайнята іншою програмою"
            else -> "Оглядаюсь. Повільно поводи телефоном у боки"
        }
    }

    private fun onLost(why: TrackingFailureReason) {
        val now = SystemClock.elapsedRealtime()
        if (!lostSince) {
            lostSince = true
            tracker.doubt()
            looks.clear()                                    // ARCore загубився: старі місця вже не про цей світ
            tour?.let { t ->
                if (t.looks.isNotEmpty()) {
                    t.looks.clear()
                    t.shots.clear()
                    t.startMs = 0
                    tourLeft = t.left.toSet()
                    toast("Камера загубила кімнату. Покажи кути спочатку, водь повільніше")
                }
            }
            worker.execute { sense.reset() }
        }
        status.text = (if (now < noticeUntil) "$notice\n" else "") + lostText(why)
        guide.visibility = View.GONE
        if (orbit == null) overlay.show(tracker, target, emptyList(), null)
    }

    /** Потоки GL і worker беруть положення карти звідси. */
    private fun rememberFrame() {
        gridFits = tracker.located && !gridLoose
        locatedNow = tracker.located
        provenNow = tracker.proven
        frameOfMap = tracker.frame
        val zero = tracker.toWorld(Vec(0.0, 0.0, 0.0))
        val m = FloatArray(16)
        listOf(Vec(1.0, 0.0, 0.0), Vec(0.0, 1.0, 0.0), Vec(0.0, 0.0, 1.0)).forEachIndexed { i, axis ->
            val a = tracker.toWorld(axis) - zero
            m[i * 4] = a.x.toFloat()
            m[i * 4 + 1] = a.y.toFloat()
            m[i * 4 + 2] = a.z.toFloat()
        }
        m[12] = zero.x.toFloat()
        m[13] = zero.y.toFloat()
        m[14] = zero.z.toFloat()
        m[15] = 1f
        mapToWorld = m
    }

    private fun onShot(shot: Shot) {
        tracker.onCamera(shot.world, shot.direction)
        val now = SystemClock.elapsedRealtime()
        trackedMs = now
        lostSince = false
        rememberFrame()
        if (tracker.located) pilot.onPose(tracker.position, tracker.heading, now)
        val visible = seen.values.filter { now - it.ms < maxOf(SHOW_MARKER_MS, frameMs * 2 + 200) }
        pace.onPose(shot.world, shot.direction, now)
        if (shot.drawn) overlay.fit = if (orbit == null) shot.fit else Fit()
        if (orbit == null && shot.drawn) overlay.show(tracker, target, visible, shot.eye)
        map.show(tracker, target)
        if (lassoDown) lassoAim = overlay.lassoAim()

        val lines = mutableListOf<String>()
        if (!openCvReady) lines += "Пошук міток не запустився"
        driveText(now)?.let { lines += it }
        alarms.current?.let { lines += "⚠️ ${it.beeps} пік: ${it.text}" }
        if (Board.notice.isNotEmpty() && !Board.motors) lines += Board.notice
        lines += when {
            tour != null -> tourText(now)
            now < noticeUntil && notice.isNotEmpty() -> notice
            !tracker.located && sense.ready && visible.isEmpty() -> "🔎 Впізнаю кімнату: повільно поводь камерою по стінах і меблях"
            !tracker.located && tracker.corners.isNotEmpty() && visible.isEmpty() -> "🔎 Наведи камеру на кут, який ти знімав"
            !tracker.located && visible.isNotEmpty() -> "Бачу мітку. Підійди до неї на 1-2 м і зроби крок убік, не зводячи камери"
            !tracker.located -> "Покажи камері будь-яку мітку з карти"
            misfit -> "⚠️ Не схоже на карту, місце може бути хибне. Поводь камерою по стінах"
            visible.any { tracker.markers[it.id] == null && !isProbe(it.id) } ->
                "Бачу нову мітку ${visible.first { tracker.markers[it.id] == null && !isProbe(it.id) }.id}. Щоб записати її, підійди на 1-2 м і зроби крок убік"
            tracker.proven -> "Знаю, де я" + (if (sense.ready && !scanning && likeness > 0) String.format(Locale.US, ". Кімната збігається на %.0f%%", likeness * 100) else "") + boundText(now)
            sense.ready && hasDepth -> "Місце приблизне, звіряю з кімнатою"
            visible.isEmpty() -> "Знаю, де я. Міток у кадрі нема" + boundText(now)
            else -> "Знаю, де я. Бачу: " + visible.joinToString { tracker.markers[it.id]?.name ?: if (isProbe(it.id)) "щуп" else "нова ${it.id}" }
        }
        if (adapting && !pilot.active && overlay.caught.isNotEmpty()) lines += "📐 Сітка тримається за ліній: ${overlay.caught.size}"
        if (parked) lines += "🅿️ Стоянка, ${pace.parkPerMinute} кадрів за хвилину. Торкнись екрана - відео стане плавним"
        if (scanning) lines += "⏺ " + (coach.onPose(shot.world, shot.direction, now)?.let { "👉 $it" } ?: "Добре, сканую далі") +
            if (hasDepth) "" else ". Цей телефон бачить лише окремі точки"
        val near = obstacle
        if (parkOn) lines += when {
            tracker.floorY == null -> "Парктронік: ще не бачу підлоги"
            !hasDepth -> "Парктронік: лише розмітка, телефон не міряє відстань"
            now - obstacleMs > 1500 -> "Парктронік: відстані ще нема, треба трохи рухатись"
            near == null -> "Парктронік: перешкод не бачу"
            else -> String.format(Locale.US, "Парктронік: перешкода за %.0f см", near * 100)
        }
        val all = SpannableStringBuilder(lines.joinToString("\n"))
        if (scanning || orbit != null) all.append("\n").append(scanText)
        status.text = all

        val goal = target
        if (goal == null || !tracker.located || overlay.edit != Edit.NONE) {
            guide.visibility = View.GONE
        } else {
            val g = tracker.guideTo(goal.pos)
            guide.visibility = View.VISIBLE
            guide.text = if (g.distance < 0.3) "«${goal.name}»: на місці"
            else String.format(Locale.US, "«%s»: %.1f м, %s", goal.name, g.distance, turnText(g.turn))
        }
    }

    /** За чим і коли карту востаннє прив'язано до кімнати. */
    private fun boundText(now: Long) =
        if (tracker.boundMs == 0L) "" else "\n🔗 Прив'язка: ${tracker.boundBy.replaceFirstChar { it.lowercase() }}, ${(now - tracker.boundMs).coerceAtLeast(0) / 1000} с тому"

    private fun turnText(turn: Double): String {
        val deg = Math.round(Math.toDegrees(abs(turn)))
        return when {
            deg < 10 -> "прямо"
            deg > 150 -> "позаду"
            turn > 0 -> "ліворуч $deg°"
            else -> "праворуч $deg°"
        }
    }

    // ==================== Вікна й дрібниці ====================

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun ready(): Boolean {
        if (running && tracker.located) return true
        toast("Спершу телефон має зрозуміти, де він. Дивись підказку зверху")
        return false
    }

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }

    private fun small(s: CharSequence) = TextView(this).apply {
        text = s
        textSize = 13f
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun check(title: String, on: Boolean, changed: (Boolean) -> Unit) = CheckBox(this).apply {
        text = title
        isChecked = on
        setOnCheckedChangeListener { _, v -> changed(v) }
    }

    private fun text(box: LinearLayout, title: String, start: String): EditText {
        box.addView(small(title))
        return EditText(this).apply {
            setText(start)
            inputType = InputType.TYPE_CLASS_TEXT
        }.also { box.addView(it) }
    }

    private fun number(box: LinearLayout, title: String, start: Int) =
        text(box, title, "$start").apply { inputType = InputType.TYPE_CLASS_NUMBER }

    private fun slider(box: LinearLayout, title: String, low: Int, high: Int, start: Int, unit: String = "%", changed: (Int) -> Unit) {
        val name = small("$title: $start$unit")
        box.addView(name)
        box.addView(SeekBar(this).apply {
            max = high - low
            progress = start - low
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    name.text = "$title: ${value + low}$unit"
                    changed(value + low)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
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
        refreshWords()
        if (tracker.markers.isEmpty()) toast("Міток на карті ще нема: без них точка зникне, коли закриєш цей екран")
        // фото того, що видно з точки, теж робимо в цю мить
        var photo: Bitmap? = null
        var named = false
        takePhoto {
            photo = it
            if (named) keepPhoto(p, it)
        }

        fun name(s: String) {
            var unique = s
            var n = 2
            while (tracker.points.any { it !== p && it.name.equals(unique, true) }) unique = "$s ${n++}"
            p.name = unique
            named = true
            store.save(tracker)
            refreshWords()
            photo?.let { keepPhoto(p, it) }
        }

        val ideas = listOf(free, "Стіл", "Двері", "Стіна", "Вікно", "Шафа", "Диван", "Кухня", "Зарядка", "База")
        AlertDialog.Builder(this).setTitle("Точку записано. Як назвати?")
            .setItems((ideas + "✏️ Інша назва").toTypedArray()) { _, i ->
                if (i < ideas.size) name(ideas[i]) else {
                    name(free)                                // якщо передумають друкувати, точка лишиться з літерою
                    askText("Назва точки", "") { name(it) }
                }
            }
            .setOnCancelListener { name(free) }
            .show()
    }

    private fun askTarget() {
        if (!ready()) return
        if (tracker.points.isEmpty()) {
            toast("Точок ще нема. Стань на місце і натисни 📍")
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
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += String.format(Locale.US, "🏎️ Швидкість: %.1f км/год", pilot.maxSpeed * 0.036) to {
            val speeds = listOf(14.0, 20.0, 28.0, 40.0, 55.0)
            choose("Найбільша швидкість", speeds.map { String.format(Locale.US, "%.1f км/год", it * 0.036) }) { k ->
                pilot.maxSpeed = speeds[k]
                store.savePilot(pilot)
            }
        }
        items += "💪 Сила автопілота: " + (if (Board.autoDegrees > 0) "${Board.autoDegrees}°" else "невідомо") to {
            val send = Board.send
            if (send == null || Board.autoDegrees == 0) toast("Підключи плату з новою прошивкою")
            else {
                val degrees = listOf(8, 12, 15, 18, 21, 25)
                choose("Найбільший кут автопілота", degrees.map { "$it°" + if (it == 15) " (звичайно)" else "" }) { k -> send("H:${degrees[k]}\n") }
            }
        }
        items += "🧭 Куди йти: стрілка на екрані" to { askTarget() }
        items += "📍 Точки (${tracker.points.size}): фото, назва, видалити" to { showPoints() }
        items += "🔳 Мітки (${tracker.markers.size})" to { showMarkers() }
        items += "📏 Перевірка похибки" to { askCheck() }
        items += "🧭 Північ: " + (if (tracker.north == null) "не задано" else "задано") to {
            if (ready()) {
                tracker.north = tracker.heading
                store.save(tracker)
                toast("Північ там, куди зараз дивиться камера")
            }
        }
        items += "🎞️ Кадри: їзда ${pace.driveFps}/с, стоянка ${pace.parkPerMinute}/хв" to { askFrames() }
        items += "🔔 Звукові попередження" to { showLog() }
        items += "📈 Журнал останньої поїздки" to { shareTrip() }
        items += "🎓 Вивчити рух заново" to {
            pilot.forwardSign = 0
            pilot.leftSign = 0
            store.savePilot(pilot)
            toast("Торкнись ▶️, і робот вивчить рух заново")
        }
        items += "📐 Розмір мітки: ${store.markerMm} мм" to { askMarkerSize() }
        items += "📁 Папка для всіх файлів: ${store.folderTitle}" to { askFolder() }
        items += "🔑 Дозволи" to { startActivity(Intent(this, PermissionsActivity::class.java)) }
        choose("Меню", items.map { it.first }) { items[it].second() }
    }

    private fun shareTrip() {
        val f = store.lastTrip()
        if (f == null) toast("Поїздок ще не було") else share(f)
    }

    private fun askMarkerSize() = askText("Сторона чорного квадрата, мм", store.markerMm.toString(), true) { s ->
        val mm = s.toIntOrNull()
        if (mm == null || mm !in 30..500) {
            toast("Від 30 до 500 мм")
        } else {
            store.markerMm = mm
            markerSide = mm / 1000.0
            tracker.forgetSights()
            store.save(tracker)
            if (tracker.markers.isNotEmpty()) toast("Записані мітки міряні старим розміром. Краще почни порожню карту")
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
            choose(p.name, listOf("✏️ Перейменувати", "🗑️ Видалити", "🖼️ Фото і звірка", "📸 Зняти фото заново")) { action ->
                if (action == 2) showPhoto(p)
                else if (action == 3) {
                    if (ready()) takePhoto {
                        keepPhoto(p, it)
                        toast("Фото точки «${p.name}» оновлено")
                    }
                } else if (action == 0) {
                    askText("Назва точки", p.name) {
                        p.name = it
                        store.save(tracker)
                        refreshWords()
                    }
                } else {
                    tracker.points.remove(p)
                    if (target === p) target = null
                    store.save(tracker)
                    refreshWords()
                }
            }
        }
    }
}
