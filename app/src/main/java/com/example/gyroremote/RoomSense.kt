package com.example.gyroremote

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Весь час звіряє побачене з відсканованою кімнатою: після запуску знаходить, де телефон стоїть,
 * далі потроху підправляє, а коли карта з'їхала - помічає це й шукає місце заново.
 * Усе, крім ready, лише з одного робочого потоку.
 */
class RoomSense {
    /** place - де ми насправді; null - поправляти нема чого. misfit - побачене не схоже на карту. */
    class Say(val place: RoomMatch.Place?, val score: Double, val misfit: Boolean)

    private var still = MapFrame(0.0, Vec(0.0, 0.0, 0.0))    // лише масштаб: як карта цього разу
    private val live = Scan(0.10)                            // остання хвилина, у координатах ARCore
    private var match: RoomMatch? = null
    private var shots = 0
    private var checked = 0
    private var all = 0
    private var eye: Vec? = null
    private var turn = 0.0
    private var bad = 0
    private var searchMs = -SEARCH_MS
    private var guess: RoomMatch.Place? = null               // схоже місце, яке треба побачити ще раз
    private var guessAt = 0

    /** Карта кімнати є, і за нею можна знайти себе. */
    @Volatile var ready = false
        private set

    fun setMap(t: Scan.Tiles?, floorY: Double?) {
        match = if (t == null || floorY == null) null else RoomMatch(t, floorY).takeIf { it.usable }
        ready = match != null
        bad = 0
        guess = null
    }

    /** ARCore губив кімнату: старі знімки вже не сходяться з новими. */
    fun reset() {
        live.clear()
        shots = 0
        checked = 0
        eye = null
        bad = 0
        guess = null
    }

    /**
     * Ще один знімок глибини. floor - висота підлоги у світі ARCore; now - як світ лежить на карті зараз
     * (null - ще не знаємо); anchors - видимі мітки: де на карті й де у світі.
     */
    fun look(
        w: Int, h: Int, depth: ShortArray, sure: ByteArray?, fx: Double, fy: Double, cx: Double, cy: Double, pose: CameraPose, facing: Double,
        floor: Double, now: MapFrame?, anchors: List<Pair<Vec, Vec>>, ms: Long
    ): Say? {
        val m = match ?: return null
        val k = now?.scale ?: 1.0
        if (abs(k - still.scale) > 0.002) {
            reset()
            still = MapFrame(0.0, Vec(0.0, 0.0, 0.0), k)
        }
        val here = pose.point(Vec(0.0, 0.0, 0.0)) * k
        if (!movedEnough(eye, here, turn, facing)) return null
        eye = here
        turn = facing
        if (shots >= KEEP) {                                  // давні знімки вже трохи з'їхали
            live.clear()
            shots = 0
            checked = 0
        }
        live.addDepth(w, h, depth, sure, fx, fy, cx, cy, pose, still)
        shots++
        all++
        if (shots < FIRST || shots - checked < EVERY) return null
        checked = shots
        val v = RoomMatch.View.of(live.tiles(), floor * k, here)
        if (v.n < 40) return null
        var score = 0.0
        if (now != null) {
            val at = m.check(v, RoomMatch.Place(now.yaw, now.shift.x, now.shift.z, 0.0))
            score = at.score
            val p = m.near(v, at)
            val off = p.of(here) - at.of(here)
            val close = hypot(off.x, off.z) < 0.5 && abs(wrapAngle(p.turn - at.turn)) < 0.2
            if (at.score >= RoomMatch.GOOD || close && p.score >= RoomMatch.GOOD && p.score > at.score + 0.1) {
                bad = 0
                guess = null
                return Say(if (close) along(v, at, p, here) else null, maxOf(at.score, p.score), false)
            }
        }
        if (ms - searchMs >= SEARCH_MS) {
            searchMs = ms
            val byMarker = if (anchors.isEmpty()) null else m.find(v, anchors.map { (a, b) -> a to b * k })
            val p = byMarker ?: m.find(v, emptyList())
            if (p != null && p.score > score + 0.15 && v.corner > 0.05) {
                val g = guess
                // самій лише формі кімнати віримо з другого разу, коли побачили щось нове
                if (byMarker != null || g != null && all - guessAt >= EVERY && (g.of(here) - p.of(here)).length < 0.3 && abs(wrapAngle(g.turn - p.turn)) < 0.15) {
                    bad = 0
                    guess = null
                    return Say(p, p.score, false)
                }
                guess = p
                guessAt = all
                return null
            }
        }
        if (now != null) bad = if (score < RoomMatch.POOR) bad + 1 else 0
        return Say(null, score, bad >= 4)
    }

    /** Видно лише одну стіну: уздовж неї місце невідоме, тож туди й не зсуваємо. */
    private fun along(v: RoomMatch.View, from: RoomMatch.Place, to: RoomMatch.Place, here: Vec): RoomMatch.Place {
        if (v.corner > 0.08) return to
        val a = from.of(here)
        val d = to.of(here) - a
        val n = v.facing.turned(to.turn)
        val k = d.x * n.x + d.z * n.z
        val e = here.turned(to.turn)
        return RoomMatch.Place(to.turn, a.x + n.x * k - e.x, a.z + n.z * k - e.z, to.score)
    }

    private companion object {
        const val FIRST = 5
        const val EVERY = 5
        const val KEEP = 70
        const val SEARCH_MS = 1200L
    }
}
