package com.example.gyroremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class PaceTest {
    @Test
    fun framesFollowTheSettings() {
        val p = Pace()
        p.driveFps = 1
        assertEquals(1000L, p.frameMs(Pace.State.DRIVE))
        assertTrue("місце рахуємо часто навіть з одним кадром", p.poseMs(Pace.State.DRIVE) <= 70 && Pilot.LOST_MS > 4 * 70)
        p.driveFps = 30
        assertEquals(33L, p.frameMs(Pace.State.DRIVE))
        p.parkPerMinute = 60
        assertEquals(1000L, p.frameMs(Pace.State.PARK))
        p.parkPerMinute = 200
        assertEquals(300L, p.frameMs(Pace.State.PARK))
        p.driveFps = 0
        p.parkPerMinute = 999
        assertEquals(1, p.driveFps)
        assertEquals(200, p.parkPerMinute)
    }

    @Test
    fun sleepsOnlyWhenNothingMoves() {
        val p = Pace()
        p.wake(0)
        // робот стоїть і ловить баланс: хитається на 5 см - це все одно стоянка
        for (t in 0L..20_000L step 100) p.onPose(Vec(0.05 * sin(t / 300.0), 0.9, 0.0), 0.05 * sin(t / 500.0), t)
        assertEquals(Pace.State.PARK, p.state(20_000, false))
        // торкнулись екрана
        p.wake(20_100)
        assertEquals(Pace.State.HAND, p.state(20_200, false))
        assertEquals(Pace.State.PARK, p.state(30_200, false))
        // взяли телефон у руки
        p.onPose(Vec(0.5, 1.2, 0.0), 0.0, 31_000)
        assertEquals(Pace.State.HAND, p.state(31_100, false))
        // їде, навіть якщо камера ще не помітила руху
        assertEquals(Pace.State.DRIVE, p.state(60_000, true))
        assertEquals(Pace.State.HAND, p.state(60_100, false))
    }
}
