package com.example.gyroremote

import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Карта кімнати: робоча копія всередині застосунку і файли в папці GiroNavi або тій, яку вибрала людина.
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

    /** Уся карта одним текстом і назад: щоб можна було скасувати. */
    fun copy(t: RoomTracker) = text(t)

    fun restore(text: String, t: RoomTracker) {
        parse(text, t)
        save(t)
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
            JSONObject().put("upright", it.upright).put("a", put(JSONObject(), it.a)).put("b", put(JSONObject(), it.b)).put("in", put(JSONObject(), it.inward)).put("curve", it.curve)
        }))
        o.put("findLines", t.findLines)
        o.put("hidden", JSONArray(t.hidden.map {
            JSONObject().put("upright", it.upright).put("a", put(JSONObject(), it.a)).put("b", put(JSONObject(), it.b))
        }))
        o.put("corners", JSONArray(t.corners.map { c ->
            val g = c.glass
            val s = c.seat
            JSONObject().put("name", c.name).put("photo", c.photo).put("degrees", c.degrees)
                .put("glass", JSONArray(listOf(g.w, g.h, g.fx, g.fy, g.cx, g.cy)))
                .put("seat", JSONArray(listOf(s.eye, s.right, s.down, s.ahead).flatMap { listOf(it.x, it.y, it.z) }))
                .put("marks", JSONArray(c.marks.toList())).put("corner", put(JSONObject(), c.corner))
                .put("left", put(JSONObject(), c.left)).put("right", put(JSONObject(), c.right)).apply {
                    c.deep?.let { d -> put("deep", JSONArray(listOf(d.w, d.h, d.fx, d.fy, d.cx, d.cy))).put("mm", pack(d.mm)) }
                }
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
        t.hidden.clear()
        t.corners.clear()
        t.findLines = true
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
                t.edges += Edge(vec(e.getJSONObject("a")), vec(e.getJSONObject("b")), e.getBoolean("upright"), vec(e.getJSONObject("in")), true, e.optBoolean("curve"))
            }
            t.findLines = o.optBoolean("findLines", true)
            val gone = o.optJSONArray("hidden") ?: JSONArray()
            for (i in 0 until gone.length()) gone.getJSONObject(i).let { e ->
                t.hidden += Edge(vec(e.getJSONObject("a")), vec(e.getJSONObject("b")), e.getBoolean("upright"))
            }
            val photos = o.optJSONArray("corners") ?: JSONArray()
            for (i in 0 until photos.length()) t.corners += corner(photos.getJSONObject(i))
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

    private fun corner(o: JSONObject): CornerPhoto {
        fun list(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
        val g = list(o.getJSONArray("glass"))
        val s = list(o.getJSONArray("seat"))
        fun axis(i: Int) = Vec(s[i * 3], s[i * 3 + 1], s[i * 3 + 2])
        val d = o.optJSONArray("deep")?.let { list(it) }
        val deep = d?.let { Deep(it[0].toInt(), it[1].toInt(), unpack(o.getString("mm"), it[0].toInt() * it[1].toInt()), it[2], it[3], it[4], it[5]) }
        return CornerPhoto(
            o.getString("name"), o.getString("photo"), o.getInt("degrees"), Glass(g[0].toInt(), g[1].toInt(), g[2], g[3], g[4], g[5]),
            Seat(axis(0), axis(1), axis(2), axis(3)), list(o.getJSONArray("marks")), vec(o.getJSONObject("corner")),
            vec(o.getJSONObject("left")), vec(o.getJSONObject("right")), deep
        )
    }

    private fun pack(mm: ShortArray): String {
        val out = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(java.util.zip.GZIPOutputStream(out)).use { d -> mm.forEach { d.writeShort(it.toInt()) } }
        return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }

    private fun unpack(s: String, n: Int): ShortArray {
        val bytes = android.util.Base64.decode(s, android.util.Base64.NO_WRAP)
        return java.io.DataInputStream(java.util.zip.GZIPInputStream(bytes.inputStream()).buffered()).use { d -> ShortArray(n) { d.readShort() } }
    }

    private fun vec(o: JSONObject) = Vec(o.getDouble("x"), o.getDouble("y"), o.getDouble("z"))
    private fun put(o: JSONObject, v: Vec) = o.put("x", v.x).put("y", v.y).put("z", v.z)

    // ==================== Папка для файлів ====================

    /** Звичайні місця: Документи/GiroNavi, а якщо телефон туди не пускає - папка застосунку. */
    @Suppress("DEPRECATION")
    private val usual: List<Folder> = listOf(
        DiskFolder(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "GiroNavi"), "Документи/GiroNavi"),
        DiskFolder(File(context.getExternalFilesDir(null) ?: context.filesDir, "GiroNavi"), "Android/data/${context.packageName}/files/GiroNavi")
    )

    /** Папка, яку вибрала людина; null - звичайна. */
    private var chosen: Folder? = settings.getString("folder", null)?.let { TreeFolder(context, Uri.parse(it)) }

    val custom get() = chosen != null

    /** Куди зараз пишемо, словами. */
    val folderTitle get() = (chosen ?: usual[0]).title

    /** Вибрана папка зникла або Android забрав доступ. */
    val folderLost get() = chosen?.alive() == false

    /** null - повернутись до звичайної папки. */
    fun setFolder(tree: Uri?) {
        chosen = tree?.let { TreeFolder(context, it) }
        settings.edit().apply { if (tree == null) remove("folder") else putString("folder", tree.toString()) }.apply()
    }

    private fun places(): List<Folder> = listOfNotNull(chosen) + usual

    /** Де шукаємо карти: лише у вибраній папці, а як вона недоступна - у звичайних. */
    private fun active(): List<Folder> = chosen?.takeIf { it.alive() }?.let { listOf(it) } ?: usual

    fun writeFile(name: String, text: String) = writeFile(name) { it.write(text.toByteArray()) }

    /** Пише файл у вибрану папку, а якщо туди не можна - у звичайну. */
    fun writeFile(name: String, fill: (OutputStream) -> Unit): Saved {
        for (p in places()) {
            try {
                return p.write(name, fill)
            } catch (_: IOException) {
                // пробуємо наступну папку
            }
        }
        throw IOException("Не вдалось записати файл: телефон не дає доступу до пам'яті")
    }

    /** Файл за повним іменем, у якій би з наших папок він не лежав. */
    fun find(name: String): Saved? = if (name.isEmpty()) null else places().firstNotNullOfOrNull { it.find(name) }

    /** Робоча копія 3D-сітки; у папці вона лежить поруч із картою, з тим самим іменем. */
    val grid = File(context.filesDir, "room.grid")

    private fun files(): List<Saved> = active().flatMap { it.list() }.filter { it.name.endsWith(".json") }
        .distinctBy { it.name }.sortedByDescending { it.time }

    /** Найновіший журнал поїздки; старіші за двадцятий прибираємо. */
    fun lastTrip(): Saved? {
        val all = active().flatMap { it.list() }.filter { it.name.startsWith("poizdka_") }.sortedByDescending { it.name }
        all.drop(20).forEach { it.delete() }
        return all.firstOrNull()
    }

    fun names() = files().map { it.name.removeSuffix(".json") }

    fun fileOf(name: String): Saved? = files().firstOrNull { it.name == "$name.json" }

    /** Наші файли в усіх папках, крім теперішньої: те, що варто скопіювати після вибору нової. */
    fun elsewhere(before: Folder?): List<Saved> {
        val here = active().first()
        val have = here.list().mapTo(HashSet()) { it.name }      // що там уже є, не чіпаємо
        return (listOfNotNull(before) + usual).filter { it !== here }.flatMap { it.list() }
            .filter { f -> OURS.any { f.name.endsWith(it) } }.sortedByDescending { it.time }.distinctBy { it.name }
            .filter { it.name !in have }
    }

    val folder: Folder? get() = chosen

    /** Копіює у теперішню папку; старі файли лишаються на місці. Повертає, скільки вдалось. */
    fun bring(files: List<Saved>): Int {
        val to = active().first()
        return files.count { f ->
            try {
                f.read().use { input -> to.write(f.name) { input.copyTo(it) } }
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    /** Копія для «Поділитися»: іншій програмі даємо лише цей один файл. */
    fun toShare(f: Saved): File {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        return File(dir, f.name).also { copy -> f.read().use { input -> copy.outputStream().use { input.copyTo(it) } } }
    }

    /** Сітку або фото змінено: у файлі цього ще нема. */
    fun touch() {
        changed = true
    }

    /** Записує теперішню карту у файл і далі працює з ним. */
    fun write(name: String, t: RoomTracker): Saved {
        keep(t)
        val f = writeFile("$name.json", text(t))
        if (grid.isFile) writeFile("$name.grid") { o -> grid.inputStream().use { it.copyTo(o) } } else f.folder.find("$name.grid")?.delete()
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
            if (saved == null) grid.delete() else saved.read().use { input -> grid.outputStream().use { input.copyTo(it) } }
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
        val f = fileOf(name)
        val ok = f?.delete() ?: false
        if (ok) f?.folder?.find("$name.grid")?.delete()
        if (ok && this.name == name) {
            this.name = ""
            changed = true
        }
        return ok
    }

    fun rename(from: String, to: String): Boolean {
        val f = fileOf(from) ?: return false
        if (fileOf(to) != null) return false
        val ok = f.rename("$to.json")
        if (ok) f.folder.find("$from.grid")?.rename("$to.grid")
        if (ok && name == from) name = to
        return ok
    }

    companion object {
        private val OURS = listOf(".json", ".grid", ".csv", ".jpg")

        /** Лише те, що дозволено в іменах файлів. */
        fun safe(name: String) = name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().take(40)
    }
}
