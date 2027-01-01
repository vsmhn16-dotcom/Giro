package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Веде робота до точки. Тут лише рішення "як швидко вперед і куди повернути", без Android.
 * Баланс, кути нахилу й гальмування - справа плати та материнки.
 */
class Pilot {
    companion object {
        const val COUNTDOWN_MS = 3000L
        const val ARRIVED = 0.25                 // метри: ближче не уточнюємо
        const val LOST_MS = 400L                 // камера мовчить довше - стоїмо
        const val GIVE_UP_MS = 2500L
        const val MAX_SPIN = 12.0                // см/с різниці коліс, близько 27 градусів за секунду
        const val LEARN_SPIN = 9.0
        const val LEARN_SPEED = 14.0
    }

    enum class Mode { IDLE, COUNTDOWN, LEARN_TURN, LEARN_PAUSE, LEARN_GO, LEARN_END, DRIVE }

    /** Команда платі, см/с, уже в її знаках. */
    class Order(val speed: Int, val spin: Int)

    var mode = Mode.IDLE
        private set
    val active get() = mode != Mode.IDLE

    /** Чому зупинились або що вийшло. */
    var message = ""
        private set
    var arrived = false
        private set

    /** Знаки плати: +1 чи -1; 0 - ще не вивчено. */
    var forwardSign = 0
    var leftSign = 0
    val learned get() = forwardSign != 0 && leftSign != 0

    /** Найбільша швидкість, см/с. */
    var maxSpeed = 28.0

    var goal: Vec? = null
        private set
    private var next = Mode.IDLE                 // що робити після відліку
    private var since = 0L                       // коли почався теперішній крок
    private var poseMs = 0L
    private var pos = Vec(0.0, 0.0, 0.0)
    private var heading = 0.0
    private var startPos = pos
    private var startHeading = 0.0
    private var nearest = 0.0
    private var turning = true
    private var turnSince = 0L
    private var moveSince = 0L
    private var movePos = pos
    private var deadline = 0L
    private var learnedLeft = 0

    fun onPose(p: Vec, h: Double, now: Long) {
        pos = p
        heading = h
        poseMs = now
    }

    fun driveTo(target: Vec, now: Long) {
        goal = target
        begin(Mode.DRIVE, now)
    }

    fun learn(now: Long) {
        goal = null
        begin(Mode.LEARN_TURN, now)
    }

    private fun begin(what: Mode, now: Long) {
        arrived = false
        message = ""
        next = what
        enter(Mode.COUNTDOWN, now)
    }

    fun secondsToStart(now: Long) = ((COUNTDOWN_MS - (now - since) + 999) / 1000).toInt().coerceAtLeast(0)

    fun stop(why: String) {
        mode = Mode.IDLE
        message = why
    }

    private fun enter(m: Mode, now: Long) {
        mode = m
        since = now
        startPos = pos
        startHeading = heading
    }

    private fun halt(why: String): Order {
        stop(why)
        return Order(0, 0)
    }

    private fun board(speed: Double, spin: Double) =
        Order(Math.round(speed * forwardSign).toInt(), Math.round(spin * leftSign).toInt())

    /** Викликати 10 разів на секунду. */
    fun step(now: Long): Order {
        val zero = Order(0, 0)
        if (mode == Mode.IDLE) return zero
        val silent = now - poseMs
        if (silent > GIVE_UP_MS) return halt("Стоп: камера загубила місце")
        if (silent > LOST_MS) return zero

        return when (mode) {
            Mode.COUNTDOWN -> {
                if (now - since >= COUNTDOWN_MS) {
                    enter(next, now)
                    nearest = Double.MAX_VALUE
                    turning = true
                    turnSince = now
                    moveSince = now
                    movePos = pos
                    goal?.let { deadline = now + 20_000 + (pos.floorDistance(it) / maxSpeed * 100 * 3000).toLong() }
                }
                zero
            }
            Mode.LEARN_TURN -> {
                val turned = wrapAngle(heading - startHeading)
                when {
                    abs(turned) > Math.toRadians(12.0) -> {
                        learnedLeft = sign(turned).toInt()
                        enter(Mode.LEARN_PAUSE, now)
                        zero
                    }
                    now - since > 7000 -> halt("Не зміг повернути. Колеса вільні? Робот не впирається?")
                    else -> Order(0, LEARN_SPIN.toInt())
                }
            }
            Mode.LEARN_PAUSE -> {
                if (now - since > 2000) enter(Mode.LEARN_GO, now)
                zero
            }
            Mode.LEARN_GO -> {
                val moved = pos - startPos
                val along = moved.x * sin(startHeading) + moved.z * cos(startHeading)
                when {
                    abs(along) > 0.15 -> {
                        forwardSign = sign(along).toInt()
                        leftSign = learnedLeft
                        enter(Mode.LEARN_END, now)
                        zero
                    }
                    now - since > 7000 -> halt("Не зміг зрушити з місця. Спробуй ще раз на рівній підлозі")
                    else -> Order(LEARN_SPEED.toInt(), 0)
                }
            }
            Mode.LEARN_END -> if (now - since > 1500) halt("Готово: знаю, де в робота перед і куди він повертає") else zero
            Mode.DRIVE -> drive(now)
            Mode.IDLE -> zero
        }
    }

    private fun drive(now: Long): Order {
        val g = goal ?: return halt("Нема точки")
        val d = g - pos
        val distance = pos.floorDistance(g)
        val turn = wrapAngle(d.azimuth - heading)                // плюс - ліворуч
        if (distance < ARRIVED || distance < 0.45 && abs(turn) > Math.toRadians(80.0)) {
            arrived = true
            return halt("На місці")
        }
        if (now > deadline) return halt("Стоп: їду надто довго")
        nearest = min(nearest, distance)
        if (distance > nearest + 0.5) return halt("Стоп: віддаляюсь від точки")

        val deg = Math.toDegrees(abs(turn))
        if (turning && deg < 8) {
            turning = false
            moveSince = now
            movePos = pos
        } else if (!turning && deg > 35) {
            turning = true
            turnSince = now
        }
        // поворот: чим більша помилка, тим швидше; на місці не повільніше за 4 см/с, інакше колеса не зрушать
        var spin = (turn * 30).coerceIn(-MAX_SPIN, MAX_SPIN)
        if (turning) {
            if (now - turnSince > 15_000) return halt("Стоп: не можу повернутись до точки")
            if (abs(spin) < 4) spin = 4 * sign(turn)
            return board(0.0, spin)
        }

        if (pos.floorDistance(movePos) > 0.1) {
            movePos = pos
            moveSince = now
        } else if (now - moveSince > 8000) {
            return halt("Стоп: колеса крутять, а робот не їде. Щось заважає?")
        }
        // до точки під'їжджаємо дедалі повільніше
        val speed = min(maxSpeed, 100 * sqrt(2 * 0.10 * max(0.0, distance - 0.12)))
        return board(max(speed, 6.0) * cos(turn), spin)
    }
}
