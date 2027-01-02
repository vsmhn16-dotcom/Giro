package com.example.gyroremote

import kotlin.math.abs

/**
 * Як часто оновлювати картинку. Рідші кадри менше гріють телефон і садять батарею.
 * Їдемо - 1-30 кадрів за секунду; усе завмерло - 60-200 кадрів за хвилину;
 * телефон у руках або хтось торкається екрана - завжди плавно.
 *
 * Місце робота під час їзди рахуємо окремо, не рідше 14 разів на секунду: інакше
 * з одним кадром за секунду він проїжджав би по пів метра наосліп.
 */
class Pace {
    enum class State { DRIVE, HAND, PARK }

    companion object {
        const val CALM_MS = 10_000L                // стільки без руху, щоб вважати стоянкою
        const val POSE_MS = 70L
        const val MOVE = 0.12                      // менше - це робот ловить баланс
        val TURN = Math.toRadians(8.0)
    }

    var driveFps = 30
        set(v) { field = v.coerceIn(1, 30) }
    var parkPerMinute = 120
        set(v) { field = v.coerceIn(60, 200) }

    private var calmSince = 0L
    private var at: Vec? = null
    private var turn = 0.0

    /** Дотик, голос, відкритий редактор: людина дивиться на екран. */
    fun wake(now: Long) {
        calmSince = now
    }

    /** Де телефон зараз, у координатах камери. */
    fun onPose(place: Vec, direction: Double, now: Long) {
        val from = at
        if (from != null && (place - from).length < MOVE && abs(wrapAngle(direction - turn)) < TURN) return
        at = place
        turn = direction
        calmSince = now
    }

    fun state(now: Long, driving: Boolean): State {
        if (driving) {
            calmSince = now                        // приїхали - ще 10 секунд показуємо плавно
            return State.DRIVE
        }
        return if (now - calmSince < CALM_MS) State.HAND else State.PARK
    }

    /** Час між кадрами на екрані. */
    fun frameMs(s: State): Long = when (s) {
        State.DRIVE -> 1000L / driveFps
        State.HAND -> 33L
        State.PARK -> 60_000L / parkPerMinute
    }

    /** Час між розрахунками місця: на ходу - часто, навіть коли картинка рідка. */
    fun poseMs(s: State): Long = if (s == State.DRIVE) minOf(POSE_MS, frameMs(s)) else frameMs(s)
}
