package com.example.gyroremote

import android.os.SystemClock

/**
 * Спільне для двох екранів: зв'язок із платою живе в MainActivity, а їде робот з екрана камери.
 * Усе тут - лише з головного потоку.
 */
object Board {
    const val MODE_STICKS = 3
    private const val ORDER_MS = 300L

    /** Надсилає рядок платі; null - головний екран закрито, зв'язку нема. */
    var send: ((String) -> Unit)? = null

    var mode = -1
    var motors = false              // галочка "нога є" за словами плати
    var wheelsKnown = false         // плата вивчила напрямок коліс
    var speedKmh = 0f
    var leanDeg = 0f
    var trimDeg = 0f                // кут рівноваги, який вивчив автопілот
    var autoState = 0               // див. рядок K у прошивці
    var autoDegrees = 0             // найбільший кут автопілота; 0 - плата ще не сказала
    private var heardMs = 0L
    private var autoMs = 0L

    var notice = ""                 // остання відмова плати, вже текстом
    private var order: Pilot.Order? = null
    private var orderMs = 0L

    private val now get() = SystemClock.elapsedRealtime()
    val online get() = send != null && now - heardMs < 1500

    fun heard() {
        heardMs = now
    }

    fun heardAuto(state: Int) {
        autoState = state
        autoMs = now
    }

    /** Прошивка без автопілота на команду J не відповідає. */
    val autoAnswers get() = now - autoMs < 1500

    fun drive(o: Pilot.Order) {
        order = o
        orderMs = now
    }

    fun release() {
        order = null
    }

    /** Рядок автопілота або null, якщо зараз керують стіки. Застаріла команда не повторюється ніколи. */
    fun line(): String? {
        val o = order ?: return null
        if (now - orderMs > ORDER_MS) return null
        return "J:${o.speed},${o.spin}\n"
    }

    fun autoProblem(): String? = when (autoState) {
        2 -> "Плата ще не знає напрямку коліс. Поїздь стіком прямо вперед-назад кілька разів"
        3 -> "Збій датчиків Hall, перевір дроти"
        4 -> "Нахил не змінюється. Робот на підставці або його тримають?"
        5 -> "Робот розігнався більше, ніж просили. Автопілот вимкнувся"
        7 -> "Колеса не зрушили. Додай сили: Меню → Сила автопілота"
        6 -> "Мотори вимкнені або не той режим"
        else -> null
    }
}
