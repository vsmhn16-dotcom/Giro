package com.example.gyroremote

import android.content.Context
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Карта кімнати: робоча копія всередині застосунку і файли в папці GiroNavi.
 * Робоча копія зберігається сама після кожної зміни, файл - лише коли людина натисне «Оновити».
 */
class MapStore(private val context: Context) {
    private val file = File(context.filesDir, "room.json")
    private val settings = context.getSharedPreferences("maps", Context.MODE_PRIVATE)
    var markerMm = 150

    /** Назва файлу, з яким працюємо; порожньо - ще не збережена у файл. */
    var name: String
        get() = settings.getString("name", "") ?: ""
        set(v) = settings.edit().putString("name", v).apply()

    /** Є зміни, яких нема у файлі. */
    var changed: Boolean
        get() = settings.getBoolean("changed", false)
        private set(v) = settings.edit().putBoolean("changed", v).apply()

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
        if (!parse(file.readText(), t)) {
            // пошкоджений файл не повинен валити застосунок, але й губити його не можна
            file.renameTo(File(file.parentFile, "room-broken.json"))
        }
    }

    fun save(t: RoomTracker) {
        keep(t)
        changed = true
    }

    private fun keep(t: RoomTracker) {
        // спершу поруч, потім заміна: якщо телефон вимкнеться посеред запису, стара карта вціліє
        val part = File(file.parentFile, "room.part")
        part.writeText(text(t))
        part.renameTo(file)
    }

    private fun text(t: RoomTracker): String {
        val o = JSONObject()
        o.put("version", 2)
        o.put("markerMm", markerMm)
        o.put("markers", JSONArray(t.markers.values.map {
            put(JSONObject(), it.pos).put("id", it.id).put("name", it.name).put("dir", it.dir).put("floor", it.floor)
        }))
        o.put("points", JSONArray(t.points.map {
            put(JSONObject(), it.pos).put("name", it.name).put("heading", it.heading).put("photo", it.photo)
        }))
        o.put("loop", JSONArray(t.loop.map { put(JSONObject(), it) }))
        o.put("edges", JSONArray(t.edges.map {
            JSONObject().put("upright", it.upright).put("a", put(JSONObject(), it.a)).put("b", put(JSONObject(), it.b)).put("in", put(JSONObject(), it.inward))
        }))
        t.floorY?.let { o.put("floorY", it) }
        t.north?.let { o.put("north", it) }
        return o.toString(1)
    }

    /** false - це не карта; тоді tracker лишається порожнім. */
    private fun parse(text: String, t: RoomTracker): Boolean {
        t.markers.clear()
        t.points.clear()
        t.loop.clear()
        t.edges.clear()
        t.floorY = null
        t.north = null
        try {
            val o = JSONObject(text)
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
                t.points += MapPoint(p.getString("name"), vec(p), p.getDouble("heading"), p.optString("photo"))
            }
            val line = o.optJSONArray("loop") ?: JSONArray()
            for (i in 0 until line.length()) t.loop += vec(line.getJSONObject(i))
            val lines = o.optJSONArray("edges") ?: JSONArray()
            for (i in 0 until lines.length()) lines.getJSONObject(i).let { e ->
                t.edges += Edge(vec(e.getJSONObject("a")), vec(e.getJSONObject("b")), e.getBoolean("upright"), vec(e.getJSONObject("in")))
            }
            if (o.has("floorY")) t.floorY = o.getDouble("floorY")
            if (o.has("north")) t.north = o.getDouble("north")
            return true
        } catch (_: Exception) {
            t.markers.clear()
            t.points.clear()
            t.loop.clear()
            t.edges.clear()
            return false
        }
    }

    private fun vec(o: JSONObject) = Vec(o.getDouble("x"), o.getDouble("y"), o.getDouble("z"))
    private fun put(o: JSONObject, v: Vec) = o.put("x", v.x).put("y", v.y).put("z", v.z)

    // ==================== Папка GiroNavi ====================

    @Suppress("DEPRECATION")
    private val shared = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "GiroNavi")

    /** Запасна папка, якщо телефон не пускає в Документи. */
    private val own get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "GiroNavi")

    fun place(f: File) = if (f.path.startsWith(shared.path)) "Документи/GiroNavi" else "Android/data/${context.packageName}/files/GiroNavi"

    fun writeFile(name: String, text: String) = writeFile(name) { it.write(text.toByteArray()) }

    /** Пише файл у GiroNavi, а якщо туди не можна - у запасну папку. */
    fun writeFile(name: String, fill: (OutputStream) -> Unit): File {
        for (dir in listOf(shared, own)) {
            try {
                if (!dir.isDirectory && !dir.mkdirs()) continue
                val f = File(dir, name)
                f.outputStream().use(fill)
                return f
            } catch (_: IOException) {
                // пробуємо наступну папку
            }
        }
        throw IOException("Не вдалось записати файл: телефон не дає доступу до пам'яті")
    }

    /** Файл із GiroNavi за повним іменем. */
    fun find(name: String): File? =
        if (name.isEmpty()) null else listOf(shared, own).map { File(it, name) }.firstOrNull { it.isFile }

    /** Робоча копія 3D-сітки; у GiroNavi вона лежить поруч із картою, з тим самим іменем. */
    val grid = File(context.filesDir, "room.grid")

    private fun files(): List<File> = listOf(shared, own)
        .flatMap { it.listFiles { f -> f.name.endsWith(".json") }?.toList() ?: emptyList() }
        .distinctBy { it.name }.sortedByDescending { it.lastModified() }

    /** Найновіший журнал поїздки; старіші за двадцятий прибираємо. */
    fun lastTrip(): File? {
        val all = listOf(shared, own)
            .flatMap { it.listFiles { f -> f.name.startsWith("poizdka_") }?.toList() ?: emptyList() }
            .sortedByDescending { it.name }
        all.drop(20).forEach { it.delete() }
        return all.firstOrNull()
    }

    fun names() = files().map { it.name.removeSuffix(".json") }

    fun fileOf(name: String): File? = files().firstOrNull { it.name == "$name.json" }

    /** Сітку або фото змінено: у файлі цього ще нема. */
    fun touch() {
        changed = true
    }

    /** Записує теперішню карту у файл і далі працює з ним. */
    fun write(name: String, t: RoomTracker): File {
        keep(t)
        val f = writeFile("$name.json", text(t))
        if (grid.isFile) writeFile("$name.grid") { o -> grid.inputStream().use { it.copyTo(o) } } else find("$name.grid")?.delete()
        this.name = name
        changed = false
        return f
    }

    /** Відкриває карту. false - файл зіпсований, тоді лишається теперішня. */
    fun open(name: String, text: String, t: RoomTracker): Boolean {
        val probe = RoomTracker()
        val oldMm = markerMm
        if (!parse(text, probe)) {
            markerMm = oldMm
            return false
        }
        parse(text, t)
        keep(t)
        val saved = find("$name.grid")
        try {
            if (saved == null) grid.delete() else saved.copyTo(grid, overwrite = true)
        } catch (_: IOException) {
            grid.delete()                                   // карта важливіша за сітку
        }
        this.name = name
        changed = false
        return true
    }

    fun openEmpty(t: RoomTracker) {
        t.clear()
        keep(t)
        grid.delete()
        name = ""
        changed = false
    }

    fun delete(name: String): Boolean {
        val ok = fileOf(name)?.delete() ?: false
        if (ok) find("$name.grid")?.delete()
        if (ok && this.name == name) {
            this.name = ""
            changed = true
        }
        return ok
    }

    fun rename(from: String, to: String): Boolean {
        val f = fileOf(from) ?: return false
        if (fileOf(to) != null) return false
        val ok = f.renameTo(File(f.parentFile, "$to.json"))
        if (ok) find("$from.grid")?.let { it.renameTo(File(it.parentFile, "$to.grid")) }
        if (ok && name == from) name = to
        return ok
    }

    companion object {
        /** Лише те, що дозволено в іменах файлів. */
        fun safe(name: String) = name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().take(40)
    }
}
