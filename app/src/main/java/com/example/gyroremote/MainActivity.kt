package com.example.gyroremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.gyroremote.databinding.ActivityMainBinding
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), SerialInputOutputManager.Listener {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.example.gyroremote.USB_PERMISSION"
        private const val ESPRESSIF_VID = 0x303A

        // BLE "Nordic UART Service" UUID - мусять збігатись з прошивкою ESP32
        private val NUS_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e9a9-e50e24dcca9e")
        private val NUS_RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e9a9-e50e24dcca9e")
        private val NUS_TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e9a9-e50e24dcca9e")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // ім'я, з яким плата рекламує себе по BLE (BLEDevice::init у прошивці)
        private const val BLE_DEVICE_NAME = "GyroBalance"
        private const val BLE_SCAN_MS = 10_000L
        // якщо Android так і не підтвердив запис - вважаємо його втраченим і йдемо далі
        private const val BLE_WRITE_TIMEOUT_MS = 500L
        private const val BLE_MAX_QUEUED_COMMANDS = 16
        // кут гіроплати: близько 44 одиниць на градус
        private const val GYRO_UNITS_PER_DEGREE = 44.0
        private const val BOARD_SILENT_MS = 2500L

        // індекс = номер режиму в прошивці
        private val MODE_NAMES = listOf(
            "ручний, без гіроплат", "заводський, 2 гіроплати",
            "заводський, 1 гіроплата", "1 гіроплата + стіки"
        )

        private const val BLE_RECONNECT_ATTEMPTS = 10
        private const val BLE_RECONNECT_DELAY_MS = 500L

        // команди -> прошивка ESP32 (однакові і для USB, і для BLE)
        private fun cmdStick(ch: Int, value: Int) = "A$ch:$value\n"
        private fun cmdInvert(ch: Int) = "I$ch\n"
        private const val CMD_SWAP = "W\n"
        private fun cmdFoot(on: Boolean) = "F:${if (on) 1 else 0}\n"
        private fun cmdSmooth(v: Int) = "G:$v\n"
        private fun cmdUnstick(ch: Int) = "U$ch\n"
        private fun cmdMode(m: Int) = "M:$m\n"
        private fun cmdMix(tenths: Int) = "D:$tenths\n"
        private fun cmdSource(second: Boolean) = "K:${if (second) 1 else 0}\n"
        private fun cmdBrake(on: Boolean) = "B:${if (on) 1 else 0}\n"
        private fun cmdLimit(tenths: Int) = "L:$tenths\n"
        private fun cmdStop(tenths: Int) = "P:$tenths\n"
        private fun cmdPush(ms: Int) = "T:$ms\n"
        private fun cmdBrakeAngle(deg: Int) = "N:$deg\n"
        private fun cmdBrakeDelay(ms: Int) = "Z:$ms\n"
        private fun cmdCalm(percent: Int) = "S:$percent\n"
        private const val CMD_FORGET = "Y\n"
        private const val LEARN_RUNS = 10
        private const val ARROW_COLOR = 0xFFFF3B30.toInt()
        private fun cmdSideBrake(left: Int, right: Int) = "R:$left,$right\n"
        private fun cmdSideSmooth(percent: Int) = "E:$percent\n"
        private fun cmdWheelLength(wheel: Int, mm: Int) = "O$wheel:$mm\n"
        private fun cmdWheelCounts(wheel: Int, n: Int) = "Q$wheel:$n\n"
        private fun cmdHallSwap(on: Boolean) = "X:${if (on) 1 else 0}\n"
        private fun cmdMirror(on: Boolean) = "V:${if (on) 1 else 0}\n"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager

    private var serialPort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    private var ioExecutor: ExecutorService? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rxLineBuffer = StringBuilder()

    private var lastStick0 = 0
    private var lastStick1 = 0

    // ---- BLE стан ----
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var bleGatt: BluetoothGatt? = null
    private var bleRxChar: BluetoothGattCharacteristic? = null
    private var bleScanning = false
    private val bleRxLineBuffer = StringBuilder()
    private val bleShownDevices = mutableSetOf<String>()   // адреси, для яких уже є кнопка
    private val bleSeenAddresses = mutableSetOf<String>()  // усі BLE-пристрої поруч (для діагностики)
    private var bleBoardSeen = false
    private val bleStopScanTask = Runnable { stopBleScan() }

    // Черга BLE-записів. Android приймає наступний запис лише після завершення
    // попереднього, тому одночасно "в польоті" завжди тільки один пакет.
    // Уся робота з цими полями - тільки в головному потоці.
    private val bleCommandQueue = ArrayDeque<String>()
    private var bleSticksPending = false
    private var bleBrakesPending = false
    private var bleSentBrakesLast = false

    // Кнопки пригальмовування коліс, відсотки. Після відпускання ще кілька разів шлемо нуль.
    private var brakeLeft = 0
    private var brakeRight = 0
    private var brakeRepeats = 0
    private val prefs by lazy { getSharedPreferences("gyroremote", Context.MODE_PRIVATE) }
    private var bleWriteInFlight = false
    private var bleWriteStartedAt = 0L

    // Автоматичне перепідключення після обриву
    private var bleDevice: BluetoothDevice? = null
    private var bleReconnectsLeft = 0
    private val bleReconnectTask = Runnable { bleDevice?.let { openBle(it) } }

    // Після (пере)підключення колеса не рушать, поки обидва стіки не побувають у центрі
    private var bleSticksLocked = false

    private lateinit var tvBoardInfo: TextView

    private val gyroText = arrayOf("Гіро A: ...", "Гіро B: ...")
    private var modeTitle = "Режим: немає даних від плати"
    private var shownMix = -1
    private var shownSmooth = -1
    private var shownBrake = listOf<Int>()
    private var shownWheels = listOf<Int>()
    private var shownPush = listOf<Int>()
    private var curveHead: List<Int>? = null
    private var footWasOn = false
    private val hallText = arrayOf("--", "--")
    private val speedText = arrayOf("--", "--")
    private val hideNoticeTask = Runnable { binding.tvNotice.visibility = View.GONE }
    private var syncingFromBoard = false   // елементи міняє плата, а не палець
    private lateinit var modeButtons: List<View>

    // Плата мовчить - старі значення на екрані лишати не можна
    private val boardSilentTask = Runnable {
        binding.tvGyro.text = "Гіроплати: немає даних від плати"
        modeTitle = "Режим: немає даних від плати"
        refreshModeHeader()
        for (i in 0..1) {
            hallText[i] = "--"
            speedText[i] = "--"
        }
        refreshWheels()
    }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startBleScan()
        } else {
            setBleStatus("BLE: немає дозволу. Дай його застосунку GyroRemote в налаштуваннях телефону")
        }
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (granted && device != null) {
                    openDevice(device)
                } else {
                    setStatus("USB: доступ не надано")
                }
            }
        }
    }

    // шле поточні значення стіків раз на 100 мс, незалежно від подій дотику -
    // захищає від втрати пакету і від "застиглого" значення при утриманні стіка
    private val resendTask = object : Runnable {
        override fun run() {
            val auto = Board.line()                  // їде з екрана камери: замість стіків
            if (auto != null) {
                writeUsb(auto)
            } else {
                writeUsb(cmdStick(0, lastStick0))
                writeUsb(cmdStick(1, lastStick1))
            }
            sendSticksBle()
            if (brakeLeft != 0 || brakeRight != 0 || brakeRepeats > 0) {
                if (brakeRepeats > 0) brakeRepeats--
                sendBrakes()
            }
            mainHandler.postDelayed(this, 100)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = btManager.adapter

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(this, permissionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        binding.joystick0.onValueChanged = { v ->
            lastStick0 = v
            writeUsb(cmdStick(0, v))
            sendSticksBle()
        }
        binding.joystick1.onValueChanged = { v ->
            lastStick1 = v
            writeUsb(cmdStick(1, v))
            sendSticksBle()
        }

        binding.joystickDrive.onValueChanged = { v ->
            lastStick0 = v
            lastStick1 = v
            writeUsb(cmdStick(0, v))
            writeUsb(cmdStick(1, v))
            sendSticksBle()
        }
        setupSideBrakes()

        binding.btnInvert0.setOnClickListener { writeLine(cmdInvert(0)) }
        binding.btnInvert1.setOnClickListener { writeLine(cmdInvert(1)) }
        binding.btnSwap.setOnClickListener { writeLine(CMD_SWAP) }
        binding.btnUnstick0.setOnClickListener { writeLine(cmdUnstick(0)) }
        binding.btnUnstick1.setOnClickListener { writeLine(cmdUnstick(1)) }
        // Android не повинен сам відновлювати ці елементи: їхній стан знає тільки плата
        listOf(
            binding.cbFoot, binding.rbMode0, binding.rbMode1, binding.rbMode2, binding.rbMode3,
            binding.rgMode, binding.cbSource1, binding.cbMirror, binding.cbHallSwap,
            binding.cbBrake
        ).forEach { it.isSaveEnabled = false }

        // Команда йде лише від пальця. Потім плата надсилає свій стан, і екран показує його.
        binding.cbFoot.setOnCheckedChangeListener { _, checked ->
            if (!syncingFromBoard) writeLine(cmdFoot(checked))
        }
        modeButtons = listOf(binding.rbMode0, binding.rbMode1, binding.rbMode2, binding.rbMode3)
        binding.rgMode.setOnCheckedChangeListener { _, id ->
            val m = modeButtons.indexOfFirst { it.id == id }
            if (!syncingFromBoard && m >= 0) writeLine(cmdMode(m))
        }
        binding.cbSource1.setOnCheckedChangeListener { _, checked ->
            if (!syncingFromBoard) writeLine(cmdSource(checked))
        }
        binding.cbMirror.setOnCheckedChangeListener { _, checked ->
            if (!syncingFromBoard) writeLine(cmdMirror(checked))
        }
        binding.cbHallSwap.setOnCheckedChangeListener { _, checked ->
            if (!syncingFromBoard) writeLine(cmdHallSwap(checked))
        }
        binding.cbBrake.setOnCheckedChangeListener { _, checked ->
            if (!syncingFromBoard) writeLine(cmdBrake(checked))
        }
        binding.btnApplyBrake.setOnClickListener { applyBrake() }
        binding.btnForget.setOnClickListener {
            writeLine(CMD_FORGET)
            binding.brakeGraph.clear()
            Toast.makeText(this, "Графік скинуто", Toast.LENGTH_SHORT).show()
        }
        binding.btnApplyWheels.setOnClickListener { applyWheels() }
        binding.btnApplyMix.setOnClickListener {
            val degrees = binding.etMix.text.toString().replace(',', '.').toDoubleOrNull()
            if (degrees != null && degrees in 0.1..30.0) {
                writeLine(cmdMix(Math.round(degrees * 10).toInt()))
                Toast.makeText(this, "Поправка: до $degrees°", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Введи число від 0.1 до 30", Toast.LENGTH_SHORT).show()
            }
        }

        binding.etSmooth.setOnEditorActionListener { v, _, _ ->
            val value = v.text.toString().toIntOrNull()
            if (value != null) writeLine(cmdSmooth(value))
            false
        }
        binding.btnApplySmooth.setOnClickListener {
            val value = binding.etSmooth.text.toString().toIntOrNull()
            if (value != null) {
                writeLine(cmdSmooth(value))
            } else {
                Toast.makeText(this, "Невірне число", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnConnect.setOnClickListener { connect() }
        binding.btnPermissions.setOnClickListener { startActivity(Intent(this, PermissionsActivity::class.java)) }
        binding.btnRoom.setOnClickListener {
            startActivity(Intent(this, RoomActivity::class.java))
        }

        // спойлери
        // Працює лише один набір стіків: відкриваєш один - другий закривається
        binding.headerDrive.setOnClickListener { showSticks(binding.containerDrive.visibility != View.VISIBLE, false) }
        binding.headerSticks.setOnClickListener { showSticks(false, binding.containerSticks.visibility != View.VISIBLE) }
        val twoSticks = prefs.getBoolean("twoSticks", false)
        showSticks(!twoSticks, twoSticks)
        binding.headerSticksButtons.setOnClickListener {
            toggleSpoiler(binding.containerSticksButtons, binding.headerSticksButtons, "Кнопки керування стіками")
        }
        binding.headerMode.setOnClickListener {
            binding.containerMode.visibility =
                if (binding.containerMode.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshModeHeader()
        }
        binding.headerBrake.setOnClickListener {
            toggleSpoiler(binding.containerBrake, binding.headerBrake, "Гальмо і графіки")
        }
        binding.headerWheels.setOnClickListener {
            toggleSpoiler(binding.containerWheels, binding.headerWheels, "Колеса і датчики")
        }
        binding.headerBle.setOnClickListener {
            toggleSpoiler(binding.containerBle, binding.headerBle, "Налаштування Bluetooth")
        }

        setHeader(binding.headerSticksButtons, false, "Кнопки керування стіками")
        setHeader(binding.headerBrake, false, "Гальмо і графіки")
        setHeader(binding.headerWheels, false, "Колеса і датчики")
        setHeader(binding.headerBle, binding.containerBle.visibility == View.VISIBLE, "Налаштування Bluetooth")
        refreshModeHeader()

        // рядок зі станом плати під статусом BLE
        tvBoardInfo = TextView(this)
        tvBoardInfo.setTextColor(binding.tvBleStatus.currentTextColor)
        binding.containerBle.addView(tvBoardInfo, 1)

        // BLE кнопки
        binding.btnBleScan.setOnClickListener {
            if (bluetoothAdapter?.isEnabled != true) {
                setBleStatus("BLE: увімкни Bluetooth в налаштуваннях телефону")
                return@setOnClickListener
            }
            clearBleDeviceList()
            showPairedBoard()
            if (hasBlePermissions()) {
                startBleScan()
            } else {
                blePermissionLauncher.launch(bleRequiredPermissions())
            }
        }
        binding.btnBleDisconnect.setOnClickListener { disconnectBle() }

        Board.send = { writeLine(it) }
        mainHandler.post(resendTask)
    }

    override fun onResume() {
        super.onResume()
        connect() // спроба авто-підключення, якщо кабель уже вставлено
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        connect()
    }

    override fun onDestroy() {
        super.onDestroy()
        Board.send = null
        Board.release()
        mainHandler.removeCallbacks(resendTask)
        mainHandler.removeCallbacks(boardSilentTask)
        mainHandler.removeCallbacks(hideNoticeTask)
        stopBleScan()
        unregisterReceiver(permissionReceiver)
        closeConnection()
        disconnectBle()
    }

    // ==================== USB ====================

    private fun findEspDevice(): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.vendorId == ESPRESSIF_VID }
            ?: usbManager.deviceList.values.firstOrNull() // якщо не Espressif - бере будь-який USB-UART
    }

    private fun connect() {
        val device = findEspDevice()
        if (device == null) {
            setStatus("USB: пристрій не знайдено")
            return
        }
        if (usbManager.hasPermission(device)) {
            openDevice(device)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_MUTABLE else 0
            val permissionIntent = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION), flags
            )
            usbManager.requestPermission(device, permissionIntent)
        }
    }

    private fun openDevice(device: UsbDevice) {
        closeConnection()

        var driver: UsbSerialDriver? = UsbSerialProber.getDefaultProber().probeDevice(device)
        if (driver == null && device.vendorId == ESPRESSIF_VID) {
            // нативний USB-CDC ESP32-S3, якого немає в таблиці драйверів - піднімаємо вручну
            driver = CdcAcmSerialDriver(device)
        }
        if (driver == null) {
            setStatus("USB: немає драйвера для пристрою")
            return
        }

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            setStatus("USB: не вдалось відкрити (дозвіл?)")
            return
        }

        val port = driver.ports[0]
        try {
            port.open(connection)
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            // НЕ чіпаємо DTR/RTS: на ESP32-S3 (нативний USB CDC) ці лінії апаратно
            // прив'язані до GPIO0/EN і будь-яка їхня зміна скидає чіп у завантажувач.
        } catch (e: Exception) {
            setStatus("USB: помилка відкриття - ${e.message}")
            return
        }

        serialPort = port
        ioExecutor = Executors.newSingleThreadExecutor()
        ioManager = SerialInputOutputManager(port, this)
        ioExecutor!!.submit(ioManager)

        setStatus("USB: підключено (${device.deviceName})")
    }

    private fun closeConnection() {
        try {
            ioManager?.stop()
        } catch (_: Exception) {
        }
        try {
            serialPort?.close()
        } catch (_: Exception) {
        }
        ioExecutor?.shutdownNow()
        ioManager = null
        serialPort = null
        ioExecutor = null
    }

    private fun setStatus(s: String) {
        mainHandler.post { binding.tvStatus.text = s }
    }

    // ---- SerialInputOutputManager.Listener (викликається з фонового потоку) ----

    override fun onNewData(data: ByteArray) {
        mainHandler.post {
            rxLineBuffer.append(String(data, Charsets.US_ASCII))
            var idx: Int
            while (rxLineBuffer.indexOf("\n").also { idx = it } >= 0) {
                val line = rxLineBuffer.substring(0, idx).trim()
                rxLineBuffer.delete(0, idx + 1)
                handleLine(line)
            }
        }
    }

    override fun onRunError(e: Exception) {
        setStatus("USB: з'єднання втрачено")
        mainHandler.post { closeConnection() }
    }

    private fun handleLine(line: String) {
        if (line.startsWith("H:")) {
            val parts = line.substring(2).split(",")
            if (parts.size == 2) {
                for (i in 0..1) hallText[i] = if (parts[i] == "n") "завада!" else "${parts[i]} Hz"
                refreshWheels()
            }
        } else if (line.startsWith("V:")) {
            val v = line.substring(2).split(",").map { it.toIntOrNull() ?: return }
            if (v.size == 2) {
                for (i in 0..1) speedText[i] = String.format(Locale.US, "%.2f м/с", v[i] / 1000.0)
                refreshWheels()
            }
        } else if (line.startsWith("J:")) {
            showBrake(line.substring(2))
        } else if (line.startsWith("O:")) {
            showWheels(line.substring(2))
        } else if (line.startsWith("P:")) {
            // тривалість ривка,найбільший кут,плавність кнопок,згладжування коливань
            val v = line.substring(2).split(",").map { it.toIntOrNull() ?: return }
            if (v.size == 4) {
                if (!sideSmoothTouched) binding.seekSideSmooth.progress = v[2]
                val numbers = listOf(v[0], v[1], v[3])
                if (numbers != shownPush) {
                    shownPush = numbers
                    binding.etPush.setText(v[0].toString())
                    binding.etBrakeAngle.setText(v[1].toString())
                    binding.etCalm.setText(v[3].toString())
                }
            }
        } else if (line.startsWith("K:")) {
            // стан автопілота,кут рівноваги,тяга нахилу,найбільший кут
            val v = line.substring(2).split(",").map { it.toIntOrNull() ?: return }
            Board.heardAuto(v[0])
            if (v.size >= 2) Board.trimDeg = v[1] / 10f
            if (v.size == 4) Board.autoDegrees = v[3]
        } else if (line.startsWith("G:")) {
            // швидкість, десяті км/год; нахил і підмішаний кут, десяті градуса; стан
            val v = line.substring(2).split(",").map { it.toIntOrNull() ?: return }
            if (v.size == 4) {
                Board.speedKmh = v[0] / 10f
                Board.leanDeg = v[1] / 10f
                binding.brakeGraph.addSample(SystemClock.elapsedRealtime(), v[0] / 10f, v[1] / 10f, v[2] / 10f, v[3])
            }
        } else if (line.startsWith("L0:")) {
            val v = line.substring(3).split(",").map { it.toIntOrNull() ?: return }
            if (v.size == 4) curveHead = v
        } else if (line.startsWith("L1:")) {
            val v = line.substring(3).split(",").map { it.toIntOrNull() ?: return }
            val head = curveHead
            if (v.size == 3 && head != null) {
                binding.brakeGraph.setCurve((head + v).map { it / 10f })
            }
        } else if (line.startsWith("L2:")) {
            showLearning(line.substring(3))
        } else if (line.startsWith("R0:")) {
            showGyro(0, line.substring(3))
        } else if (line.startsWith("R1:")) {
            showGyro(1, line.substring(3))
        } else if (line.startsWith("C:")) {
            showConfig(line.substring(2))
        } else if (line.startsWith("E:")) {
            showNotice(line.substring(2))
        } else if (line.startsWith("S:")) {
            val v = line.substring(2).split(",").map { it.toIntOrNull() ?: return }
            if (v.size == 4) {
                tvBoardInfo.text = "Плата: працює ${v[1]} с, запуск: ${resetReasonText(v[0])}\n" +
                    "Захист 300 мс спрацював: A - ${v[2]}, B - ${v[3]}"
            }
        }
    }

    // "кут,нога,кадрів за секунду,втрат ритму" або "x", коли гіроплати не чути
    private fun showGyro(index: Int, data: String) {
        val name = if (index == 0) "A (ліва)" else "B (права)"
        gyroText[index] = if (data == "x") {
            "Гіро $name: немає сигналу"
        } else if (data == "e") {
            "Гіро $name: неможливий кут. Вимкни гіроборд, постав рівно, увімкни"
        } else {
            val v = data.split(",").map { it.toIntOrNull() ?: return }
            if (v.size != 4) return
            val degrees = String.format(Locale.US, "%.1f", v[0] / GYRO_UNITS_PER_DEGREE)
            "Гіро $name: $degrees°, нога ${if (v[1] == 1) "є" else "нема"}, ${v[2]} к/с, збоїв ${v[3]}"
        }
        binding.tvGyro.text = gyroText.joinToString("\n")
        boardDataReceived()
    }

    private fun boardDataReceived() {
        Board.heard()
        mainHandler.removeCallbacks(boardSilentTask)
        mainHandler.postDelayed(boardSilentTask, BOARD_SILENT_MS)
    }

    // Стан плати: режим,галочка ноги,десяті градуса,гіроплата,знак іншого колеса,плавний газ.
    // Плата головна: елементи на екрані показують те, що насправді діє в ній.
    private fun showConfig(data: String) {
        val v = data.split(",").map { it.toIntOrNull() ?: return }
        if (v.size != 6 || v[0] !in MODE_NAMES.indices) return
        boardDataReceived()

        syncingFromBoard = true
        binding.rgMode.check(modeButtons[v[0]].id)
        binding.cbFoot.isChecked = v[1] == 1
        binding.cbSource1.isChecked = v[3] == 1
        binding.cbMirror.isChecked = v[4] == 1
        syncingFromBoard = false

        Board.mode = v[0]
        Board.motors = v[1] == 1
        modeTitle = "Режим: ${MODE_NAMES[v[0]]}"
        refreshModeHeader()
        // числа міняємо лише коли вони змінились у платі, щоб не заважати друкувати
        if (v[2] != shownMix) {
            shownMix = v[2]
            binding.etMix.setText(String.format(Locale.US, "%.1f", v[2] / 10.0))
        }
        if (v[5] != shownSmooth) {
            shownSmooth = v[5]
            binding.etSmooth.setText(v[5].toString())
        }
        // старе повідомлення ховаємо лише в мить увімкнення моторів
        val footOn = v[1] == 1
        if (footOn && !footWasOn) binding.tvNotice.visibility = View.GONE
        footWasOn = footOn
    }

    private fun refreshModeHeader() {
        val open = binding.containerMode.visibility == View.VISIBLE
        setHeader(binding.headerMode, open, modeTitle)
    }

    private fun showNotice(code: String) {
        binding.tvNotice.text = when (code) {
            "1" -> "Спершу зніми галочку \"нога є\", потім міняй режим або датчики"
            "2" -> "Не увімкнено: нахил понад 15°. Постав рівно і спробуй ще раз"
            "3" -> "Мотори вимкнено: нахил понад 35°, робот упав"
            "4" -> "Мотори вимкнено: немає сигналу потрібної гіроплати"
            "5" -> "Гальмо скасовано: робот не відкинувся назад. Він на підставці, або його щось тримає?"
            "6" -> "Гальмо скасовано: збій датчиків Hall, перевір дроти"
            else -> return
        }
        Board.notice = binding.tvNotice.text.toString()
        binding.tvNotice.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideNoticeTask)
        // відмови зникають самі, а причина зупинки лишається до наступного увімкнення
        if (code == "1" || code == "2" || code == "5" || code == "6") mainHandler.postDelayed(hideNoticeTask, 8000)
    }

    // коди esp_reset_reason() з прошивки
    private fun resetReasonText(code: Int): String = when (code) {
        1 -> "увімкнення живлення"
        3 -> "програмний перезапуск"
        4, 5, 6, 7 -> "ЗБІЙ ПРОГРАМИ (код $code)"
        9 -> "ПРОСІЛО ЖИВЛЕННЯ"
        11 -> "через USB"
        else -> "код $code"
    }

    private fun refreshWheels() {
        binding.tvHall0.text = "Ліве: ${speedText[0]}\n${hallText[0]}"
        binding.tvHall1.text = "Праве: ${speedText[1]}\n${hallText[1]}"
    }

    // гальмо увімкнене,обмеження десяті км/год,Hall навхрест,пауза мс,час зупинки десяті секунди
    private fun showBrake(data: String) {
        val v = data.split(",").map { it.toIntOrNull() ?: return }
        if (v.size != 5) return
        syncingFromBoard = true
        binding.cbBrake.isChecked = v[0] == 1
        binding.cbHallSwap.isChecked = v[2] == 1
        syncingFromBoard = false
        val numbers = listOf(v[1], v[3], v[4])
        if (numbers != shownBrake) {
            shownBrake = numbers
            binding.etLimit.setText(String.format(Locale.US, "%.1f", v[1] / 10.0))
            binding.etBrakeDelay.setText(v[3].toString())
            binding.etStop.setText(String.format(Locale.US, "%.1f", v[4] / 10.0))
        }
    }

    // вивчено гальмувань,тривалість останнього мс,біти стану,чому не було гальма. Біти: +1/+2 напрямок лівого/правого
    // відомий, +4/+8 датчики лівого/правого справні, +16 робот на підставці
    private fun showLearning(data: String) {
        val v = data.split(",").map { it.toIntOrNull() ?: return }
        if (v.size != 4) return
        val known = v[2] and 3 == 3
        Board.wheelsKnown = known
        val lines = mutableListOf<String>()
        if (!known) {
            lines += "Плата ще вивчає напрямок коліс. Поїздь прямо вперед-назад кілька разів, гальмо ввімкнеться само"
        } else if (v[0] < LEARN_RUNS) {
            lines += "Навчання: ${v[0]} з $LEARN_RUNS гальмувань. Розганяйся на різну швидкість і гальмуй"
        } else {
            lines += "Вивчено гальмувань: ${v[0]}. Графік далі уточнюється сам"
        }
        if (v[1] > 0) lines += String.format(Locale.US, "Останнє гальмування: %.1f с", v[1] / 1000.0)
        val why = when (v[3]) {
            1 -> "воно вимкнене галочкою"
            2 -> "плата ще не знає напрямку коліс"
            3 -> "збій датчиків Hall, перевір дроти"
            4 -> "нахил не мінявся, ніби робот на підставці"
            5 -> "швидкість була менша за 1 км/год"
            else -> null
        }
        if (why != null) lines += "Після відпускання стіків гальма не було: $why"
        if (v[2] and 16 != 0) lines += "Робот на підставці: нахил не міняється, гальмо не працює"
        binding.tvLearn.text = lines.joinToString("\n")

        fun state(wheel: Int) = when {
            v[2] and (4 shl wheel) == 0 -> "ОБРИВ або немає живлення датчиків"
            v[2] and (1 shl wheel) != 0 -> "працюють, напрямок відомий"
            else -> "працюють, напрямок ще вивчається"
        }
        binding.tvHallInfo.text = "Датчики Hall\nЛіве (GPIO8, 6, 10): ${state(0)}\nПраве (GPIO9, 7, 11): ${state(1)}"
    }

    private fun applyBrake() {
        val limit = tenths(binding.etLimit.text)
        val stop = tenths(binding.etStop.text)
        val push = binding.etPush.text.toString().toIntOrNull()
        val angle = binding.etBrakeAngle.text.toString().toIntOrNull()
        val delay = binding.etBrakeDelay.text.toString().toIntOrNull()
        val calm = binding.etCalm.text.toString().toIntOrNull()
        val error = when {
            calm == null || calm !in 0..100 -> "Згладжування: від 0 до 100 %"
            limit == null || limit !in 0..150 -> "Обмеження швидкості: від 0 до 15 км/год"
            stop == null || stop !in 10..50 -> "Час зупинки: від 1 до 5 секунд"
            push == null || push !in 200..1500 -> "Ривок: від 200 до 1500 мс"
            angle == null || angle !in 3..25 -> "Кут гальма: від 3 до 25 градусів"
            delay == null || delay !in 0..2000 -> "Пауза: від 0 до 2000 мс"
            else -> null
        }
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            return
        }
        writeLine(cmdLimit(limit!!))
        writeLine(cmdStop(stop!!))
        writeLine(cmdPush(push!!))
        writeLine(cmdBrakeAngle(angle!!))
        writeLine(cmdCalm(calm!!))
        writeLine(cmdBrakeDelay(delay!!))
        Toast.makeText(this, "Надіслано на плату", Toast.LENGTH_SHORT).show()
    }

    private fun tenths(text: CharSequence): Int? =
        text.toString().replace(',', '.').toDoubleOrNull()?.let { Math.round(it * 10).toInt() }

    // коло лівого в мм,коло правого,відліків лівого,відліків правого
    private fun showWheels(data: String) {
        val v = data.split(",").map { it.toIntOrNull() ?: return }
        if (v.size != 4 || v == shownWheels) return
        shownWheels = v
        binding.etCirc0.setText(String.format(Locale.US, "%.1f", v[0] / 10.0))
        binding.etCirc1.setText(String.format(Locale.US, "%.1f", v[1] / 10.0))
        binding.etCounts0.setText(v[2].toString())
        binding.etCounts1.setText(v[3].toString())
    }

    private fun applyWheels() {
        val circ = listOf(tenths(binding.etCirc0.text), tenths(binding.etCirc1.text))
        val counts = listOf(binding.etCounts0, binding.etCounts1).map { it.text.toString().toIntOrNull() }

        val error = when {
            circ.any { it == null || it !in 100..2000 } -> "Довжина кола: від 10 до 200 см"
            counts.any { it == null || it !in 1..400 } -> "Відліків на оберт: від 1 до 400"
            else -> null
        }
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            return
        }
        for (i in 0..1) {
            writeLine(cmdWheelLength(i, circ[i]!!))
            writeLine(cmdWheelCounts(i, counts[i]!!))
        }
        Toast.makeText(this, "Надіслано на плату", Toast.LENGTH_SHORT).show()
    }

    // ==================== Відправка команд (USB + BLE одночасно) ====================

    private fun writeLine(s: String) {
        writeUsb(s)
        queueBleCommand(s)
    }

    private fun writeUsb(s: String) {
        val port = serialPort
        if (port != null) {
            try {
                port.write(s.toByteArray(Charsets.US_ASCII), 200)
            } catch (_: Exception) {
                // кабель висмикнули чи щось зависло - просто ігноруємо цей пакет
            }
        }
    }

    // ==================== BLE ====================

    private fun bleRequiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun hasBlePermissions(): Boolean {
        return bleRequiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    // Android 11 і старші не віддають результатів BLE-сканування, коли в телефоні
    // вимкнена геолокація. Помилки при цьому немає - список просто порожній.
    private fun isLocationNeededButOff(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return false
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            !lm.isLocationEnabled
        } else {
            !lm.isProviderEnabled(LocationManager.GPS_PROVIDER) &&
                !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    private fun clearBleDeviceList() {
        bleShownDevices.clear()
        binding.llBleDevices.removeAllViews()
    }

    private fun addBleDeviceButton(device: BluetoothDevice, label: String) {
        if (!bleShownDevices.add(device.address)) return
        val btn = Button(this)
        btn.text = label
        btn.setOnClickListener {
            stopBleScan()
            connectBle(device)
        }
        binding.llBleDevices.addView(btn)
    }

    // Плату, вже збережену в налаштуваннях телефону, можна підключити без сканування.
    @SuppressLint("MissingPermission")
    private fun showPairedBoard() {
        try {
            bluetoothAdapter?.bondedDevices
                ?.filter { it.name == BLE_DEVICE_NAME }
                ?.forEach { addBleDeviceButton(it, "$BLE_DEVICE_NAME - збережений (${it.address})") }
        } catch (_: SecurityException) {
            // Android 12+: дозволу ще немає, кнопка з'явиться після сканування
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        stopBleScan()
        showPairedBoard()

        if (isLocationNeededButOff()) {
            setBleStatus("BLE: увімкни геолокацію (GPS) і натисни \"Сканувати\" ще раз. Без неї Android не показує BLE-пристрої")
            Toast.makeText(this, "Увімкни геолокацію", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            } catch (_: Exception) {
            }
            return
        }

        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            setBleStatus("BLE: адаптер недоступний")
            return
        }
        bleScanner = scanner
        bleSeenAddresses.clear()
        bleBoardSeen = false
        setBleStatus("BLE: сканування...")

        // Без апаратного фільтра: плату впізнаємо самі, за сервісом або за ім'ям.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        bleScanning = true
        try {
            scanner.startScan(null, settings, bleScanCallback)
        } catch (e: Exception) {
            bleScanning = false
            setBleStatus("BLE: сканування не запустилось - ${e.message}")
            return
        }
        mainHandler.postDelayed(bleStopScanTask, BLE_SCAN_MS)
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        mainHandler.removeCallbacks(bleStopScanTask)
        if (!bleScanning) return
        bleScanning = false
        try {
            bleScanner?.stopScan(bleScanCallback)
        } catch (_: Exception) {
        }
        setBleStatus(
            when {
                bleBoardSeen -> "BLE: плату знайдено, натисни на неї в списку"
                bleSeenAddresses.isEmpty() ->
                    "BLE: не видно жодного пристрою. Перевір геолокацію і дозвіл для застосунку"
                else ->
                    "BLE: $BLE_DEVICE_NAME не видно (інших пристроїв поруч: ${bleSeenAddresses.size}). " +
                        "Перевір живлення плати або натисни на ній RESET"
            }
        )
    }

    private val bleScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = result.scanRecord?.deviceName ?: device.name
            val hasService = result.scanRecord?.serviceUuids?.contains(ParcelUuid(NUS_SERVICE_UUID)) == true
            val isBoard = hasService || name == BLE_DEVICE_NAME
            mainHandler.post {
                if (!bleScanning) return@post
                bleSeenAddresses.add(device.address)
                if (isBoard) {
                    bleBoardSeen = true
                    addBleDeviceButton(device, "${name ?: "BLE пристрій"} (${device.address})")
                    setBleStatus("BLE: плату знайдено, натисни на неї в списку")
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            mainHandler.post {
                bleScanning = false
                mainHandler.removeCallbacks(bleStopScanTask)
                setBleStatus("BLE: помилка сканування ($errorCode)")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectBle(device: BluetoothDevice) {
        disconnectBle()
        bleDevice = device
        openBle(device)
    }

    @SuppressLint("MissingPermission")
    private fun openBle(device: BluetoothDevice) {
        setBleStatus("BLE: підключення...")
        // TRANSPORT_LE обов'язково: ESP32-S3 не має звичайного (Classic) Bluetooth
        bleGatt = device.connectGatt(this, false, bleGattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    private fun disconnectBle() {
        mainHandler.removeCallbacks(bleReconnectTask)
        bleDevice = null
        bleReconnectsLeft = 0
        try {
            bleGatt?.disconnect()
            bleGatt?.close()
        } catch (_: Exception) {
        }
        bleGatt = null
        resetBleLink()
        setBleStatus("BLE: відключено")
    }

    private fun resetBleLink() {
        bleRxChar = null
        bleCommandQueue.clear()
        bleSticksPending = false
        bleBrakesPending = false
        bleWriteInFlight = false
        bleRxLineBuffer.setLength(0)
    }

    // Канал готовий: з цього моменту черга може писати в плату.
    @SuppressLint("MissingPermission")
    private fun onBleReady(gatt: BluetoothGatt) {
        if (gatt !== bleGatt || bleRxChar != null) return
        val rx = gatt.getService(NUS_SERVICE_UUID)?.getCharacteristic(NUS_RX_UUID)
        if (rx == null) {
            setBleStatus("BLE: у пристрою немає каналу команд")
            return
        }
        bleRxChar = rx
        bleReconnectsLeft = BLE_RECONNECT_ATTEMPTS
        bleSticksLocked = lastStick0 != 0 || lastStick1 != 0
        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        setBleStatus("BLE: підключено (${gatt.device.name ?: gatt.device.address})")
    }

    // Колбеки приходять з фонового потоку, тому все переносимо в головний.
    private val bleGattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (gatt !== bleGatt) return@post // відповідь від старого підключення
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    setBleStatus("BLE: з'єднано, пошук сервісів...")
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    gatt.close()
                    bleGatt = null
                    resetBleLink()
                    if (bleReconnectsLeft > 0) {
                        val attempt = BLE_RECONNECT_ATTEMPTS - bleReconnectsLeft + 1
                        bleReconnectsLeft--
                        setBleStatus("BLE: зв'язок втрачено (код $status), перепідключення $attempt/$BLE_RECONNECT_ATTEMPTS...")
                        mainHandler.postDelayed(bleReconnectTask, BLE_RECONNECT_DELAY_MS)
                    } else {
                        setBleStatus(
                            "BLE: не вдалось підключитись (код $status). Видали $BLE_DEVICE_NAME " +
                                "з налаштувань Bluetooth телефону, натисни RESET на платі і спробуй ще раз"
                        )
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (gatt !== bleGatt) return@post
                val service = gatt.getService(NUS_SERVICE_UUID)
                if (service == null) {
                    setBleStatus("BLE: сервіс не знайдено (код $status, не та прошивка?)")
                    return@post
                }
                // Спершу вмикаємо сповіщення, і лише після відповіді дозволяємо команди:
                // дві операції одночасно Android не виконує.
                val txChar = service.getCharacteristic(NUS_TX_UUID)
                val cccd = txChar?.getDescriptor(CCCD_UUID)
                var waitForDescriptor = false
                if (txChar != null && cccd != null) {
                    gatt.setCharacteristicNotification(txChar, true)
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    waitForDescriptor = gatt.writeDescriptor(cccd)
                }
                if (!waitForDescriptor) onBleReady(gatt)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            mainHandler.post { onBleReady(gatt) }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
        ) {
            mainHandler.post {
                if (gatt !== bleGatt) return@post
                bleWriteInFlight = false
                pumpBle()
            }
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val bytes = characteristic.value ?: return
            mainHandler.post {
                bleRxLineBuffer.append(String(bytes, Charsets.US_ASCII))
                var idx: Int
                while (bleRxLineBuffer.indexOf("\n").also { idx = it } >= 0) {
                    val line = bleRxLineBuffer.substring(0, idx).trim()
                    bleRxLineBuffer.delete(0, idx + 1)
                    handleLine(line)
                }
            }
        }
    }

    // ---- Черга BLE-записів ----

    // Кнопки (I, W, F, G, U): кожна команда важлива, тому йдуть по черзі.
    private fun queueBleCommand(s: String) {
        if (bleRxChar == null) return
        if (bleCommandQueue.size >= BLE_MAX_QUEUED_COMMANDS) bleCommandQueue.removeFirst()
        bleCommandQueue.addLast(s)
        pumpBle()
    }

    // Стіки: важливе лише найсвіжіше положення, тому не накопичуємо, а ставимо позначку.
    private fun sendSticksBle() {
        if (bleRxChar == null) return
        if (lastStick0 == 0 && lastStick1 == 0) bleSticksLocked = false
        bleSticksPending = true
        pumpBle()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun pumpBle() {
        val gatt = bleGatt ?: return
        val char = bleRxChar ?: return
        val now = SystemClock.elapsedRealtime()
        if (bleWriteInFlight && now - bleWriteStartedAt < BLE_WRITE_TIMEOUT_MS) return

        val command = bleCommandQueue.firstOrNull()
        var brakes = false
        val packet = when {
            command != null -> command
            // Обидва колеса завжди одним пакетом: не більше 18 байт, вміщується в
            // стандартні 20. Так колесо 1 не може лишитись на старому куті.
            bleBrakesPending && (!bleSticksPending || !bleSentBrakesLast) -> {
                brakes = true
                cmdSideBrake(brakeLeft, brakeRight)
            }
            bleSticksPending && Board.line() != null -> Board.line() ?: return
            bleSticksPending && bleSticksLocked -> cmdStick(0, 0) + cmdStick(1, 0)
            bleSticksPending -> cmdStick(0, lastStick0) + cmdStick(1, lastStick1)
            else -> return
        }

        char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        char.value = packet.toByteArray(Charsets.US_ASCII)
        val accepted = try {
            gatt.writeCharacteristic(char)
        } catch (_: Exception) {
            false
        }
        bleWriteInFlight = accepted
        if (accepted) {
            bleWriteStartedAt = now
            when {
                command != null -> bleCommandQueue.removeFirst()
                brakes -> bleBrakesPending = false
                else -> bleSticksPending = false
            }
            if (command == null) bleSentBrakesLast = brakes
        }
        // Якщо не прийнято - пакет лишається, наступна спроба не пізніше ніж за 100 мс (resendTask).
    }

    private fun setBleStatus(s: String) {
        mainHandler.post { binding.tvBleStatus.text = s }
    }

    // ==================== Пригальмовування одного колеса ====================

    private var sideSmoothTouched = false

    private fun sendBrakes() {
        writeUsb(cmdSideBrake(brakeLeft, brakeRight))
        if (bleRxChar == null) return
        bleBrakesPending = true
        pumpBle()
    }

    private fun setSideBrakes(left: Int, right: Int) {
        if (left == brakeLeft && right == brakeRight) return
        brakeLeft = left
        brakeRight = right
        brakeRepeats = 5
        sendBrakes()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSideBrakes() {
        // Кнопка діє, поки її тримають
        fun hold(button: View, press: (Int) -> Unit) {
            button.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        v.isPressed = true
                        v.alpha = 0.6f
                        press(binding.seekSideForce.progress)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        v.alpha = 1f
                        press(0)
                    }
                }
                true
            }
        }
        hold(binding.btnBrakeLeft) { setSideBrakes(it, brakeRight) }
        hold(binding.btnBrakeRight) { setSideBrakes(brakeLeft, it) }

        binding.seekSideForce.progress = prefs.getInt("sideForce", 100)
        binding.seekSideForce.setOnSeekBarChangeListener(onSeek(
            change = { binding.tvSideForce.text = "Сила пригальмовування: $it%" },
            done = { prefs.edit().putInt("sideForce", it).apply() }
        ))
        binding.tvSideForce.text = "Сила пригальмовування: ${binding.seekSideForce.progress}%"

        binding.seekSideSmooth.setOnSeekBarChangeListener(onSeek(
            change = { binding.tvSideSmooth.text = "Плавність пригальмовування: $it%" },
            start = { sideSmoothTouched = true },
            done = {
                writeLine(cmdSideSmooth(it))
                // даємо платі час відповісти новим значенням
                mainHandler.postDelayed({ sideSmoothTouched = false }, 1500)
            }
        ))
    }

    private fun onSeek(change: (Int) -> Unit, start: () -> Unit = {}, done: (Int) -> Unit) =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = change(progress)
            override fun onStartTrackingTouch(bar: SeekBar) {
                bar.parent?.requestDisallowInterceptTouchEvent(true)
                start()
            }
            override fun onStopTrackingTouch(bar: SeekBar) = done(bar.progress)
        }

    // ==================== Спойлери ====================

    private fun showSticks(one: Boolean, two: Boolean) {
        binding.containerDrive.visibility = if (one) View.VISIBLE else View.GONE
        binding.containerSticks.visibility = if (two) View.VISIBLE else View.GONE
        setHeader(binding.headerDrive, one, "Один стік на два колеса")
        setHeader(binding.headerSticks, two, "Два окремі стіки")
        if (one || two) prefs.edit().putBoolean("twoSticks", two).apply()

        // сховані стіки не повинні залишити газ чи гальмо увімкненими
        binding.joystickDrive.reset()
        binding.joystick0.reset()
        binding.joystick1.reset()
        lastStick0 = 0
        lastStick1 = 0
        writeUsb(cmdStick(0, 0))
        writeUsb(cmdStick(1, 0))
        sendSticksBle()
        setSideBrakes(0, 0)
    }

    private fun toggleSpoiler(container: View, header: TextView, title: String) {
        val show = container.visibility != View.VISIBLE
        container.visibility = if (show) View.VISIBLE else View.GONE
        setHeader(header, show, title)
    }

    // Велика червона стрілка: вниз - відкрито, вправо - закрито
    private fun setHeader(header: TextView, open: Boolean, title: String) {
        val text = SpannableString((if (open) "▼  " else "►  ") + title)
        text.setSpan(ForegroundColorSpan(ARROW_COLOR), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(RelativeSizeSpan(1.7f), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        header.text = text
    }
}
