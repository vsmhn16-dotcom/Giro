package com.example.gyroremote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.material.button.MaterialButton
import com.google.ar.core.ArCoreApk

/** Один екран з усім, що телефон має дозволити застосунку. */
class PermissionsActivity : AppCompatActivity() {
    private lateinit var list: LinearLayout

    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        // після двох відмов Android більше не питає - відкриваємо налаштування застосунку
        val blocked = answers.any { (p, ok) -> !ok && !ActivityCompat.shouldShowRequestPermissionRationale(this, p) }
        if (blocked) openAppSettings()
        refresh()
    }

    private class Item(val name: String, val why: String, val ok: Boolean, val button: String, val action: () -> Unit)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bg))
            addView(list)
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun bluetoothPermissions() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun openAppSettings() = open(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
    )

    private fun open(i: Intent) {
        try {
            startActivity(i)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun items(): List<Item> {
        val items = mutableListOf<Item>()
        items += Item("Камера", "бачити кімнату й мітки", granted(Manifest.permission.CAMERA), "Дозволити") {
            ask.launch(arrayOf(Manifest.permission.CAMERA))
        }
        items += Item("Мікрофон", "голосові команди. З Vosk звук не виходить за межі телефона, з Google іде на його сервери", granted(Manifest.permission.RECORD_AUDIO), "Дозволити") {
            ask.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            items += Item("Пам'ять", "зберігати карти в папку GiroNavi", granted(Manifest.permission.WRITE_EXTERNAL_STORAGE), "Дозволити") {
                ask.launch(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
            }
        }
        val ar = ArCoreApk.getInstance().checkAvailability(this)
        if (ar.isTransient) list.postDelayed({ if (!isFinishing) refresh() }, 500)
        val arText = when (ar) {
            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD -> "треба оновити"
            ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> "треба встановити"
            ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> "телефон не підтримує"
            else -> "рахувати місце телефона в кімнаті"
        }
        items += Item("Сервіси Google Play для AR", arText, ar == ArCoreApk.Availability.SUPPORTED_INSTALLED, "Відкрити") {
            open(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.ar.core")))
        }
        val old = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
        items += Item(
            if (old) "Місцезнаходження" else "Bluetooth",
            if (old) "Android вимагає його для пошуку плати по Bluetooth" else "зв'язок із платою",
            bluetoothPermissions().all { granted(it) }, "Дозволити"
        ) { ask.launch(bluetoothPermissions().toTypedArray()) }
        if (old) {
            val on = LocationManagerCompat.isLocationEnabled(getSystemService(Context.LOCATION_SERVICE) as LocationManager)
            items += Item("GPS увімкнено", "без нього не видно плату по Bluetooth", on, "Увімкнути") {
                open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        items += Item(
            "Без обмежень батареї", "щоб телефон не присипляв застосунок. У списку вибери GiroRobot",
            power.isIgnoringBatteryOptimizations(packageName), "Відкрити"
        ) { open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        return items
    }

    private fun refresh() {
        list.removeAllViews()
        val ink = ContextCompat.getColor(this, R.color.text)
        list.addView(TextView(this).apply {
            text = "Дозволи"
            textSize = 22f
            setTextColor(ink)
        })
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
        val all = items()
        for (i in all) {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(4))
            }
            row.addView(TextView(this).apply {
                text = (if (i.ok) "✓ " else "✗ ") + i.name + "\n" + i.why
                textSize = 15f
                setTextColor(if (i.ok) 0xFF2ECC71.toInt() else ink)
            }, LinearLayout.LayoutParams(0, wrap, 1f))
            if (!i.ok) row.addView(MaterialButton(this).apply {
                text = i.button
                isAllCaps = false
                setOnClickListener { i.action() }
            })
            list.addView(row)
        }
        val missing = (listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO) + bluetoothPermissions()).filter { !granted(it) }
        if (missing.isNotEmpty()) list.addView(MaterialButton(this).apply {
            text = "Дозволити все"
            isAllCaps = false
            setOnClickListener { ask.launch(missing.toTypedArray()) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap).apply { topMargin = dp(16) })
        list.addView(MaterialButton(this).apply {
            text = "Назад"
            isAllCaps = false
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap).apply { topMargin = dp(8) })
    }
}
