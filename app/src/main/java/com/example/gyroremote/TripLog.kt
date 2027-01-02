package com.example.gyroremote

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Журнал поїздки: 10 рядків на секунду. По ньому видно, чому робот їхав невпевнено. */
class TripLog {
    private val rows = StringBuilder()
    private var startMs = 0L
    private var count = 0
    val empty get() = count < 20

    fun start(now: Long, title: String) {
        rows.setLength(0)
        rows.append("# ").append(title).append('\n')
        rows.append("ms,mode,x,z,heading,order_speed,order_spin,kmh,lean,trim,auto,obstacle\n")
        startMs = now
        count = 0
    }

    fun add(now: Long, p: Pilot, pos: Vec, heading: Double, o: Pilot.Order, obstacle: Double?) {
        if (count++ > 12_000) return                     // 20 хвилин - і досить
        rows.append(
            String.format(
                Locale.US, "%d,%s,%.3f,%.3f,%.3f,%d,%d,%.1f,%.1f,%.1f,%d,%s\n", now - startMs, p.mode, pos.x, pos.z, heading,
                o.speed, o.spin, Board.speedKmh, Board.leanDeg, Board.trimDeg, Board.autoState,
                obstacle?.let { String.format(Locale.US, "%.2f", it) } ?: ""
            )
        )
    }

    fun finish(message: String): String = rows.append("# ").append(message).append('\n').toString()

    fun fileName() = "poizdka_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()) + ".csv"
}
