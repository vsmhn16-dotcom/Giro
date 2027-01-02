package com.example.gyroremote

/**
 * Хто зараз веде робота з екрана камери і що робить СТОП. Без Android, щоб перевіряти тестом.
 *
 * СТОП завжди означає одне: зупинитись і стояти. Скільки б разів його не натиснули,
 * автопілот не відпускає робота, бо інакше той покотився б сам. Відпускає лише release().
 */
class Driver(val pilot: Pilot) {
    /** Автопілот тримає робота: їде або стоїть на місці. */
    var holding = false
        private set

    fun start(action: () -> Unit) {
        holding = true
        action()
    }

    fun stop(why: String): Pilot.Order {
        if (pilot.active) pilot.stop(why)
        holding = true
        return Pilot.Order(0, 0)
    }

    fun release() {
        pilot.stop("")
        holding = false
    }

    /** Наступна команда платі; null - керує не автопілот. problem - чому плата не може їхати. */
    fun tick(now: Long, online: Boolean, motors: Boolean, problem: String?): Pilot.Order? {
        if (!online || !motors) {
            if (pilot.active) pilot.stop(if (!online) "Стоп: зник зв'язок із платою" else "Стоп: мотори вимкнено")
            if (!motors) holding = false
            return null
        }
        if (!holding) return null
        if (problem != null && pilot.active && pilot.mode != Pilot.Mode.COUNTDOWN) pilot.stop("Стоп. $problem")
        return pilot.step(now)
    }
}
