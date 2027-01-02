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
        const val AHEAD = 0.5                    // на лінії дивимось на стільки метрів уперед
        const val OFF_LINE = 0.8                 // далі від лінії - стоп
        const val BACK_SPEED = 14.0              // назад камера не бачить, тому повільно
        const val BLOCKED_MS = 20_000L           // стільки чекаємо, доки перешкода зникне
    }

    enum class Mode { IDLE, COUNTDOWN, LEARN_TURN, LEARN_PAUSE, LEARN_GO, LEARN_END, DRIVE, TURN, BACK, LOOP }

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

    /**
     * Скільки дозволяє парктронік: 1 - їдь, 0,5 - повільніше, 0 - вперед не можна.
     * Повертати на місці можна завжди.
     */
    var clearance = 1.0

    /** Стоїмо, бо попереду перешкода. */
    var blocked = false
        private set
    private var blockedSince = 0L

    private var line: Loop? = null
    private var laps = 1                         // 0 - без кінця
    private var along = 0.0                      // скільки метрів лінії пройдено
    private var lineStart = 0.0
    private var joined = false                   // уже на лінії чи ще під'їжджаємо
    private var aim = 0.0                        // напрямок для TURN і BACK
    private var backMeters = 0.0
    private var smoothTurn = 0.0
    private var lastSpeed = 0.0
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

    /** Повернутись на кут від теперішнього напрямку: плюс - ліворуч. */
    fun turnBy(angle: Double, now: Long) = turnTo(wrapAngle(heading + angle), now)

    fun turnTo(direction: Double, now: Long) {
        goal = null
        aim = direction
        begin(Mode.TURN, now)
    }

    fun back(meters: Double, now: Long) {
        goal = null
        backMeters = meters
        begin(Mode.BACK, now)
    }

    /** Їхати по лінії стільки кіл; 0 - доки не зупинять. */
    fun follow(loop: Loop, count: Int, now: Long) {
        goal = null
        line = loop
        laps = count
        along = 0.0
        joined = false
        lineStart = loop.nearest(pos, 0.0, loop.length)
        begin(Mode.LOOP, now)
    }

    val lapsDone get() = line?.let { (along / it.length).toInt() } ?: 0

    private fun begin(what: Mode, now: Long) {
        arrived = false
        message = ""
        next = what
        blocked = false
        smoothTurn = 0.0
        lastSpeed = 0.0
        enter(Mode.COUNTDOWN, now)
    }

    fun secondsToStart(now: Long) = ((COUNTDOWN_MS - (now - since) + 999) / 1000).toInt().coerceAtLeast(0)

    fun stop(why: String) {
        mode = Mode.IDLE
        blocked = false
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

    private fun board(speed: Double, spin: Double): Order {
        // швидкість міняємо плавно: різкі команди розхитують робота
        lastSpeed = if (speed <= 0) speed else min(speed, max(lastSpeed, 0.0) + 2.0)
        return Order(Math.round(lastSpeed * forwardSign).toInt(), Math.round(spin * leftSign).toInt())
    }

    /** Кут до цілі без тремтіння: верх робота хитається, і камера разом із ним. */
    private fun calm(turn: Double): Double {
        smoothTurn = if (abs(wrapAngle(turn - smoothTurn)) > 0.5) turn else wrapAngle(smoothTurn + wrapAngle(turn - smoothTurn) * 0.4)
        return smoothTurn
    }

    private fun spinFor(turn: Double): Double =
        if (abs(turn) < 0.03) 0.0 else (turn * 30).coerceIn(-MAX_SPIN, MAX_SPIN)

    /** На місці колеса не зрушать, якщо просити менше 4 см/с. */
    private fun spinInPlace(turn: Double) = spinFor(turn).let { if (abs(it) < 4) 4 * sign(turn) else it }

    /** Враховує парктронік. null - стоїмо надто довго, їзду закінчено. */
    private fun careful(speed: Double, now: Long): Double? {
        if (clearance > 0) {
            blocked = false
            return speed * clearance
        }
        if (!blocked) {
            blocked = true
            blockedSince = now
        }
        moveSince = now                          // стоїмо не тому, що застрягли
        deadline += 100
        return if (now - blockedSince > BLOCKED_MS) null else 0.0
    }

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
                    smoothTurn = 0.0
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
            Mode.TURN -> {
                val left = calm(wrapAngle(aim - heading))
                when {
                    abs(left) < Math.toRadians(6.0) -> {
                        arrived = true
                        halt("Повернувся")
                    }
                    now - since > 20_000 -> halt("Стоп: не можу повернутись")
                    else -> board(0.0, spinInPlace(left))
                }
            }
            Mode.BACK -> {
                val moved = pos - startPos
                val done = -(moved.x * sin(startHeading) + moved.z * cos(startHeading))
                when {
                    done > backMeters - 0.1 -> {
                        arrived = true
                        halt("Проїхав назад")
                    }
                    now - since > 12_000 + backMeters * 15_000 -> halt("Стоп: не можу від'їхати назад")
                    done < -0.4 -> halt("Стоп: їду не туди")
                    else -> board(-min(BACK_SPEED, maxSpeed), spinFor(calm(wrapAngle(startHeading - heading))))
                }
            }
            Mode.LOOP -> followLine(now)
            Mode.IDLE -> zero
        }
    }

    private fun drive(now: Long): Order {
        val g = goal ?: return halt("Нема точки")
        val d = g - pos
        val distance = pos.floorDistance(g)
        val exact = wrapAngle(d.azimuth - heading)               // плюс - ліворуч
        val turn = calm(exact)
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
        if (turning) {
            if (now - turnSince > 15_000) return halt("Стоп: не можу повернутись до точки")
            return board(0.0, spinInPlace(turn))
        }

        if (stuck(now)) return halt("Стоп: колеса крутять, а робот не їде. Щось заважає?")
        // до точки під'їжджаємо дедалі повільніше
        val speed = min(maxSpeed, 100 * sqrt(2 * 0.10 * max(0.0, distance - 0.12)))
        val allowed = careful(max(speed, 6.0) * cos(turn), now) ?: return halt("Стоп: перешкода не зникає")
        return board(allowed, spinFor(turn))
    }

    private fun stuck(now: Long): Boolean {
        if (pos.floorDistance(movePos) > 0.1) {
            movePos = pos
            moveSince = now
        }
        return now - moveSince > 8000
    }

    private fun followLine(now: Long): Order {
        val l = line ?: return halt("Нема лінії")
        // шукаємо себе лише трохи попереду й позаду: сусідня сторона периметра може бути ближче
        val s = lineStart + along
        val here = l.nearest(pos, s - 0.15, s + 0.6)
        along = max(along, here - lineStart)
        val off = l.at(lineStart + along).floorDistance(pos)
        if (!joined) {
            if (off < 0.3) joined = true
            if (now - since > 60_000) return halt("Стоп: не можу доїхати до лінії")
        } else if (off > OFF_LINE) {
            return halt("Стоп: надто далеко від лінії")
        }
        if (laps > 0 && along >= laps * l.length) {
            arrived = true
            return halt(if (laps == 1) "Периметр пройдено" else "Пройдено кіл: $laps")
        }
        // далеко від лінії - їдемо до неї, на лінії - до точки трохи попереду
        val target = l.at(lineStart + along + if (off > 0.6) 0.15 else AHEAD)
        val turn = calm(wrapAngle((target - pos).azimuth - heading))
        val deg = Math.toDegrees(abs(turn))
        if (turning && deg < 12) {
            turning = false
            moveSince = now
            movePos = pos
        } else if (!turning && deg > 60) {
            turning = true
            turnSince = now
        }
        if (turning) {
            if (now - turnSince > 15_000) return halt("Стоп: не можу повернутись до лінії")
            return board(0.0, spinInPlace(turn))
        }
        if (stuck(now)) return halt("Стоп: колеса крутять, а робот не їде. Щось заважає?")
        val allowed = careful(maxSpeed * max(0.35, cos(turn) * cos(turn)), now) ?: return halt("Стоп: перешкода не зникає")
        return board(allowed, (turn * 36).coerceIn(-MAX_SPIN, MAX_SPIN))
    }
}
