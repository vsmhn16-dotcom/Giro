package com.example.gyroremote

import kotlin.math.abs

/**
 * Звукові коди: 2, 3, 4 або 5 коротких сигналів поспіль, повтор кожні 3 секунди.
 * Якщо причин кілька, звучить найважливіша, тобто з більшою кількістю сигналів.
 */
class Alarms {
    enum class Code(val beeps: Int, val text: String) {
        TILT(2, "сильний нахил"),
        OBSTACLE(2, "перешкода попереду"),
        LOST(3, "загубив місце"),
        LINK(4, "зник зв'язок із платою"),
        FELL(5, "мотори вимкнулись самі, робот міг упасти")
    }

    class State(
        val online: Boolean, val motors: Boolean, val tracking: Boolean,
        val blocked: Boolean, val leanDeg: Float
    )

    class Entry(val ms: Long, val code: Code)

    companion object {
        const val REPEAT_MS = 3000L
        const val LOST_MS = 1200L
        const val TILT_DEG = 25f
        const val KEEP = 20
    }

    /** Останні попередження, найновіше - перше. */
    val log = ArrayDeque<Entry>()

    var current: Code? = null
        private set

    /** 4 і 5 звучать, доки людина не підтвердить. */
    val needsConfirm get() = current == Code.LINK || current == Code.FELL

    private var hadMotors = false
    private var offSince = -1L
    private var lostSince = -1L
    private var fell = false
    private var link = false
    private var beepedMs = Long.MIN_VALUE / 2

    /** Людина сама вимикає мотори: це не падіння. */
    fun userMotorsOff() {
        hadMotors = false
    }

    fun confirm() {
        fell = false
        link = false
        hadMotors = false
    }

    /** Повертає код, якщо саме зараз треба подати сигнал. wall - час для журналу. */
    fun tick(now: Long, wall: Long, s: State): Code? {
        if (s.online) {
            if (link) link = false                          // зв'язок повернувся сам
            if (s.motors) {
                hadMotors = true
                offSince = -1
                fell = false
            } else if (hadMotors) {
                if (offSince < 0) offSince = now
                if (now - offSince > 400) {
                    fell = true
                    hadMotors = false
                }
            }
        } else if (hadMotors) {
            link = true
        }
        if (s.tracking || !s.motors) lostSince = -1 else if (lostSince < 0) lostSince = now

        val code = when {
            fell -> Code.FELL
            link -> Code.LINK
            lostSince >= 0 && now - lostSince > LOST_MS -> Code.LOST
            s.motors && s.blocked -> Code.OBSTACLE
            s.motors && abs(s.leanDeg) > TILT_DEG -> Code.TILT
            else -> null
        }
        if (code != current) {
            current = code
            if (code == null) return null
            log.addFirst(Entry(wall, code))
            while (log.size > KEEP) log.removeLast()
            beepedMs = now
            return code
        }
        if (code == null || now - beepedMs < REPEAT_MS) return null
        beepedMs = now
        return code
    }
}
