package com.example.gyroremote

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Зберігає карту кімнати (мітки й точки) у файл застосунку. */
class MapStore(context: Context) {
    private val file = File(context.filesDir, "room.json")
    var markerMm = 150

    // Напрямки й швидкість - про робота, а не про кімнату, тому живуть окремо від карти
    private val prefs = context.getSharedPreferences("pilot", Context.MODE_PRIVATE)

    fun loadPilot(p: Pilot) {
        p.forwardSign = prefs.getInt("forward", 0)
        p.leftSign = prefs.getInt("left", 0)
        p.maxSpeed = prefs.getFloat("speed", 28f).toDouble()
    }

    fun savePilot(p: Pilot) {
        prefs.edit().putInt("forward", p.forwardSign).putInt("left", p.leftSign).putFloat("speed", p.maxSpeed.toFloat()).apply()
    }

    fun load(t: RoomTracker) {
        if (!file.exists()) return
        try {
            val o = JSONObject(file.readText())
            markerMm = o.optInt("markerMm", 150)
            val ms = o.getJSONArray("markers")
            for (i in 0 until ms.length()) {
                val m = ms.getJSONObject(i)
                val id = m.getInt("id")
                t.markers[id] = MapMarker(id, m.getString("name"), vec(m), m.getDouble("dir"), m.getBoolean("floor"))
            }
            val ps = o.getJSONArray("points")
            for (i in 0 until ps.length()) {
                val p = ps.getJSONObject(i)
                t.points += MapPoint(p.getString("name"), vec(p), p.getDouble("heading"))
            }
        } catch (_: Exception) {
            // пошкоджений файл не повинен валити застосунок, але й губити його не можна
            file.renameTo(File(file.parentFile, "room-broken.json"))
            t.markers.clear()
            t.points.clear()
        }
    }

    fun save(t: RoomTracker) {
        val o = JSONObject()
        o.put("version", 1)
        o.put("markerMm", markerMm)
        o.put("markers", JSONArray(t.markers.values.map {
            put(JSONObject(), it.pos).put("id", it.id).put("name", it.name).put("dir", it.dir).put("floor", it.floor)
        }))
        o.put("points", JSONArray(t.points.map {
            put(JSONObject(), it.pos).put("name", it.name).put("heading", it.heading)
        }))
        // спершу поруч, потім заміна: якщо телефон вимкнеться посеред запису, стара карта вціліє
        val part = File(file.parentFile, "room.part")
        part.writeText(o.toString())
        part.renameTo(file)
    }

    private fun vec(o: JSONObject) = Vec(o.getDouble("x"), o.getDouble("y"), o.getDouble("z"))
    private fun put(o: JSONObject, v: Vec) = o.put("x", v.x).put("y", v.y).put("z", v.z)
}
