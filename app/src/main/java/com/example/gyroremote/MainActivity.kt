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
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.view.View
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

        // команди -> прошивка ESP32 (однакові і для USB, і для BLE)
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

    // ---- BLE стан ----
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var bleGatt: BluetoothGatt? = null
    private var bleRxChar: BluetoothGattCharacteristic? = null
    private var bleScanning = false
    private val bleRxLineBuffer = StringBuilder()
    private val bleFoundDevices = linkedMapOf<String, BluetoothDevice>()

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startBleScan()
        } else {
            setBleStatus("BLE: немає дозволів")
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
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = btManager.adapter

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
        binding.btnApplySmooth.setOnClickListener {
            val value = binding.etSmooth.text.toString().toIntOrNull()
            if (value != null) {
                writeLine(cmdSmooth(value))
            } else {
                Toast.makeText(this, "Невірне число", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnConnect.setOnClickListener { connect() }

        // спойлери
        binding.headerSticksButtons.setOnClickListener {
            toggleSpoiler(binding.containerSticksButtons, binding.headerSticksButtons, "Кнопки керування стіками")
        }
        binding.headerBle.setOnClickListener {
            toggleSpoiler(binding.containerBle, binding.headerBle, "Налаштування Bluetooth")
        }

        // BLE кнопки
        binding.btnBleScan.setOnClickListener {
            if (bluetoothAdapter?.isEnabled != true) {
                setBleStatus("BLE: увімкни Bluetooth в налаштуваннях телефону")
                return@setOnClickListener
            }
            if (hasBlePermissions()) {
                startBleScan()
            } else {
                blePermissionLauncher.launch(bleRequiredPermissions())
            }
        }
        binding.btnBleDisconnect.setOnClickListener { disconnectBle() }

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
                setHall(binding.tvHall0, parts[0])
                setHall(binding.tvHall1, parts[1])
            }
        }
    }

    private fun setHall(view: TextView, value: String) {
        view.text = "$value Hz"
    }

    // ==================== Відправка команд (USB + BLE одночасно) ====================

    private fun writeLine(s: String) {
        val port = serialPort
        if (port != null) {
            try {
                port.write(s.toByteArray(Charsets.US_ASCII), 200)
            } catch (_: Exception) {
                // кабель висмикнули чи щось зависло - просто ігноруємо цей пакет
            }
        }
        writeBle(s)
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

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            setBleStatus("BLE: адаптер недоступний")
            return
        }
        bleScanner = scanner
        bleFoundDevices.clear()
        binding.llBleDevices.removeAllViews()
        setBleStatus("BLE: сканування...")

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(NUS_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        bleScanning = true
        scanner.startScan(listOf(filter), settings, bleScanCallback)
        mainHandler.postDelayed({ stopBleScan() }, 8000)
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        if (!bleScanning) return
        bleScanning = false
        try {
            bleScanner?.stopScan(bleScanCallback)
        } catch (_: Exception) {
        }
        if (bleFoundDevices.isEmpty()) {
            setBleStatus("BLE: нічого не знайдено")
        } else {
            setBleStatus("BLE: оберіть пристрій зі списку")
        }
    }

    private val bleScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            if (bleFoundDevices.containsKey(device.address)) return
            bleFoundDevices[device.address] = device
            val label = (device.name ?: "BLE пристрій") + " (${device.address})"
            mainHandler.post {
                val btn = Button(this@MainActivity)
                btn.text = label
                btn.setOnClickListener {
                    stopBleScan()
                    connectBle(device)
                }
                binding.llBleDevices.addView(btn)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            bleScanning = false
            setBleStatus("BLE: помилка сканування ($errorCode)")
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectBle(device: BluetoothDevice) {
        disconnectBle()
        setBleStatus("BLE: підключення...")
        bleGatt = device.connectGatt(this, false, bleGattCallback)
    }

    @SuppressLint("MissingPermission")
    private fun disconnectBle() {
        try {
            bleGatt?.disconnect()
            bleGatt?.close()
        } catch (_: Exception) {
        }
        bleGatt = null
        bleRxChar = null
        setBleStatus("BLE: відключено")
    }

    private val bleGattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setBleStatus("BLE: з'єднано, пошук сервісів...")
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                setBleStatus("BLE: з'єднання втрачено")
                bleRxChar = null
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val service = gatt.getService(NUS_SERVICE_UUID)
            if (service == null) {
                setBleStatus("BLE: сервіс не знайдено (не той пристрій?)")
                return
            }
            bleRxChar = service.getCharacteristic(NUS_RX_UUID)
            val txChar = service.getCharacteristic(NUS_TX_UUID)
            if (txChar != null) {
                gatt.setCharacteristicNotification(txChar, true)
                val cccd = txChar.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(cccd)
                }
            }
            setBleStatus("BLE: підключено (${gatt.device.name ?: gatt.device.address})")
        }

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

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun writeBle(s: String) {
        val gatt = bleGatt ?: return
        val char = bleRxChar ?: return
        char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        char.value = s.toByteArray(Charsets.US_ASCII)
        try {
            gatt.writeCharacteristic(char)
        } catch (_: Exception) {
        }
    }

    private fun setBleStatus(s: String) {
        mainHandler.post { binding.tvBleStatus.text = s }
    }

    // ==================== Спойлери ====================

    private fun toggleSpoiler(container: View, header: TextView, title: String) {
        val show = container.visibility != View.VISIBLE
        container.visibility = if (show) View.VISIBLE else View.GONE
        header.text = (if (show) "▾ " else "▸ ") + title
    }
}
