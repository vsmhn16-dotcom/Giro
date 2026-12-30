package com.example.gyroremote

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.gyroremote.databinding.ActivityMainBinding
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), SerialInputOutputManager.Listener {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.example.gyroremote.USB_PERMISSION"
        private const val ESPRESSIF_VID = 0x303A

        // команди -> прошивка ESP32
        private fun cmdStick(ch: Int, value: Int) = "A$ch:$value\n"
        private fun cmdInvert(ch: Int) = "I$ch\n"
        private const val CMD_SWAP = "W\n"
        private fun cmdFoot(on: Boolean) = "F:${if (on) 1 else 0}\n"
        private fun cmdSmooth(v: Int) = "G:$v\n"
        private fun cmdUnstick(ch: Int) = "U$ch\n"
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
            writeLine(cmdStick(0, lastStick0))
            writeLine(cmdStick(1, lastStick1))
            mainHandler.postDelayed(this, 100)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(this, permissionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        binding.joystick0.onValueChanged = { v ->
            lastStick0 = v
            writeLine(cmdStick(0, v))
        }
        binding.joystick1.onValueChanged = { v ->
            lastStick1 = v
            writeLine(cmdStick(1, v))
        }

        binding.btnInvert0.setOnClickListener { writeLine(cmdInvert(0)) }
        binding.btnInvert1.setOnClickListener { writeLine(cmdInvert(1)) }
        binding.btnSwap.setOnClickListener { writeLine(CMD_SWAP) }
        binding.btnUnstick0.setOnClickListener { writeLine(cmdUnstick(0)) }
        binding.btnUnstick1.setOnClickListener { writeLine(cmdUnstick(1)) }
        binding.cbFoot.setOnCheckedChangeListener { _, checked -> writeLine(cmdFoot(checked)) }

        binding.etSmooth.setOnEditorActionListener { v, _, _ ->
            val value = v.text.toString().toIntOrNull()
            if (value != null) writeLine(cmdSmooth(value))
            false
        }

        binding.btnConnect.setOnClickListener { connect() }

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
        mainHandler.removeCallbacks(resendTask)
        unregisterReceiver(permissionReceiver)
        closeConnection()
    }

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

    private fun writeLine(s: String) {
        val port = serialPort ?: return
        try {
            port.write(s.toByteArray(Charsets.US_ASCII), 200)
        } catch (_: Exception) {
            // кабель висмикнули чи щось зависло - просто ігноруємо цей пакет
        }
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
                setHall(binding.tvHall0, parts[0])
                setHall(binding.tvHall1, parts[1])
            }
        }
    }

    private fun setHall(view: TextView, value: String) {
        view.text = "$value Hz"
    }
}
