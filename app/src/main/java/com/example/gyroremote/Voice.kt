package com.example.gyroremote

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/** Слова робота: слухає без інтернету (Vosk) і відповідає голосом телефона. */
class Voice(private val context: Context) {
    private companion object {
        const val RATE = 16000
        const val SITE = "https://alphacephei.com/vosk/models/"
        const val TAIL_MS = 500L                  // стільки після відповіді ще чути відлуння
    }

    class ModelKind(val file: String, val title: String)

    val kinds = listOf(
        ModelKind("vosk-model-small-uk-v3-nano", "мала, 73 МБ"),
        ModelKind("vosk-model-small-uk-v3-small", "більша, 133 МБ")
    )

    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("voice", Context.MODE_PRIVATE)
    private val modelDir = File(context.filesDir, "vosk-uk")

    /** Робот почув фразу; кілька варіантів, найімовірніший - перший. Викликається в головному потоці. */
    var onText: (List<String>) -> Unit = {}

    /** Почув «стоп», не чекаючи кінця фрази. */
    var onStop: () -> Unit = {}

    /** Гучність мікрофона 0..1: видно, чи він узагалі чує. */
    var onLevel: (Float) -> Unit = {}

    /** Що чує просто зараз, ще до кінця фрази. */
    var onPartial: (String) -> Unit = {}

    /** Стан для людини: завантаження, помилки. */
    var onState: (String) -> Unit = {}

    // ==================== Налаштування ====================

    /** Чим розпізнаємо. Порожньо - людина ще не вибирала. */
    enum class Engine(val title: String) {
        GOOGLE("Google: розуміє найкраще. Звук іде на сервери Google"),
        GOOGLE_OFFLINE("Google без інтернету: спершу завантаж у ньому українську"),
        VOSK("Vosk: звук не виходить з телефона, але українську розуміє погано")
    }

    var engine: Engine?
        get() = prefs.getString("engine", null)?.let { s -> Engine.values().firstOrNull { it.name == s } }
        set(v) = prefs.edit().putString("engine", v?.name).apply()

    val hasGoogle get() = SpeechRecognizer.isRecognitionAvailable(context)
    private val google get() = engine == Engine.GOOGLE || engine == Engine.GOOGLE_OFFLINE

    /** Чи все є, щоб слухати вибраним способом. */
    val canListen get() = if (google) hasGoogle else hasModel

    /** Vosk без списку команд: пише все, що чує. Для перевірки. */
    var anyWords: Boolean
        get() = prefs.getBoolean("anyWords", false)
        set(v) = prefs.edit().putBoolean("anyWords", v).apply()

    var listen: Boolean
        get() = prefs.getBoolean("listen", false)
        set(v) = prefs.edit().putBoolean("listen", v).apply()
    var name: String
        get() = prefs.getString("name", "Робот") ?: "Робот"
        set(v) = prefs.edit().putString("name", v).apply()

    /** Ще варіанти, як розпізнавач чує ім'я, через кому. */
    var alias: String
        get() = prefs.getString("alias", "") ?: ""
        set(v) = prefs.edit().putString("alias", v).apply()
    /** Свої запитання й відповіді. */
    var own: List<Pair<String, String>>
        get() = try {
            val all = JSONArray(prefs.getString("own", "[]"))
            (0 until all.length()).map { all.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
        } catch (_: Exception) {
            emptyList()
        }
        set(v) = prefs.edit().putString("own", JSONArray(v.map { JSONArray(listOf(it.first, it.second)) }).toString()).apply()
    var needName: Boolean
        get() = prefs.getBoolean("needName", true)
        set(v) = prefs.edit().putBoolean("needName", v).apply()
    var answer: Boolean
        get() = prefs.getBoolean("answer", true)
        set(v) = prefs.edit().putBoolean("answer", v).apply()
    var locked: Boolean
        get() = prefs.getBoolean("locked", false)
        set(v) = prefs.edit().putBoolean("locked", v).apply()
    var rate: Int
        get() = prefs.getInt("rate", 100)
        set(v) = prefs.edit().putInt("rate", v).apply()
    var pitch: Int
        get() = prefs.getInt("pitch", 100)
        set(v) = prefs.edit().putInt("pitch", v).apply()
    var volume: Int
        get() = prefs.getInt("volume", 100)
        set(v) = prefs.edit().putInt("volume", v).apply()

    val names: List<String>
        get() = (listOf(name) + alias.split(",")).map { Commands.clean(it) }.filter { it.isNotEmpty() && !it.contains(' ') }.distinct()
            .ifEmpty { listOf("робот") }

    // ==================== Модель ====================

    val hasModel get() = File(modelDir, "ready").exists()

    @Volatile var downloading = false
        private set

    fun download(kind: ModelKind) {
        if (downloading) return
        downloading = true
        stopListening()
        thread(name = "model") {
            val zip = File(context.cacheDir, "model.zip")
            val fresh = File(context.filesDir, "vosk-new")
            var problem: String? = null
            try {
                fetch(SITE + kind.file + ".zip", zip)
                tell("Розпаковую...")
                fresh.deleteRecursively()
                unpack(zip, fresh)
                File(fresh, "ready").writeText(kind.file)
                modelDir.deleteRecursively()
                if (!fresh.renameTo(modelDir)) throw IOException("не вдалось записати")
            } catch (e: Exception) {
                problem = "Модель не завантажилась: ${e.message ?: "нема інтернету"}"
                fresh.deleteRecursively()
            }
            zip.delete()
            main.post {
                downloading = false
                onState(problem ?: "Модель готова")
                if (problem == null && listen) startListening()
            }
        }
    }

    private fun tell(s: String) = main.post { onState(s) }

    private fun fetch(address: String, to: File, what: String = "Завантажую модель") {
        val c = URL(address).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) throw IOException("сайт відповів ${c.responseCode}")
            val total = c.contentLengthLong
            var done = 0L
            var shown = -1L
            c.inputStream.use { input ->
                FileOutputStream(to).use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        val p = if (total > 0) done * 100 / total else done / 1_000_000
                        if (p != shown) {
                            shown = p
                            tell(if (total > 0) "$what: $p%" else "$what: $p МБ")
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("зв'язок обірвався")
        } finally {
            c.disconnect()
        }
    }

    /** В архіві все лежить в одній папці; кладемо її вміст просто в dir. */
    private fun unpack(zip: File, dir: File) {
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.substringAfter('/', "")
                if (name.isEmpty()) continue
                val f = File(dir, name)
                // архів не повинен писати поза своєю папкою
                if (!f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) throw IOException("зіпсований архів")
                if (e.isDirectory) f.mkdirs() else {
                    f.parentFile?.mkdirs()
                    FileOutputStream(f).use { z.copyTo(it) }
                }
            }
        }
        if (!File(dir, "conf").exists() && !File(dir, "am").exists()) throw IOException("це не модель Vosk")
    }

    // ==================== Слухаємо ====================

    private var ear: Ear? = null
    private var phrases = listOf<String>()
    private var googleEar: GoogleEar? = null
    val listening get() = ear != null || googleEar != null

    /** Наступну фразу розпізнати будь-якими словами: людина називає точку. */
    @Volatile var freeSpeech = false

    fun setPhrases(list: List<String>) {
        if (list == phrases) return
        phrases = list
        ear?.phrases = list
    }

    /** Чому не можемо слухати; null - слухаємо. */
    fun startListening(): String? {
        if (listening) return null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "Потрібен дозвіл на мікрофон"
        }
        if (google) {
            if (!hasGoogle) return "На телефоні нема розпізнавання Google. Постав програму Google або вибери Vosk"
            googleEar = GoogleEar(engine == Engine.GOOGLE_OFFLINE).also { it.start() }
            return null
        }
        if (downloading) return "Модель ще завантажується"
        if (!hasModel) return "Спершу завантаж модель мови: 🎤 Голос"
        ear = Ear(phrases).also { it.start() }
        return null
    }

    fun stopListening() {
        ear?.alive = false
        ear = null
        googleEar?.close()
        googleEar = null
    }

    /**
     * Розпізнавання Google. Воно слухає по одній фразі й щоразу вимикається, тож відразу
     * починаємо знову. Усе в головному потоці: так вимагає Android.
     */
    private inner class GoogleEar(private val offline: Boolean) : RecognitionListener {
        private var alive = true
        private val recognizer = SpeechRecognizer.createSpeechRecognizer(context).also { it.setRecognitionListener(this) }
        private val sound = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        private var muted = false
        private var stopped = false
        private var told = false
        private var lastMs = 0L
        private val begin = Runnable { start() }
        private val loud = Runnable { mute(false) }
        private val guard = object : Runnable {
            override fun run() {
                if (!alive) return
                // служба інколи мовчки засинає
                if (System.currentTimeMillis() - lastMs > 15_000) {
                    recognizer.cancel()
                    again(200)
                }
                main.postDelayed(this, 5000)
            }
        }

        init {
            main.postDelayed(guard, 5000)
        }

        fun start() {
            if (!alive) return
            stopped = false
            lastMs = System.currentTimeMillis()
            if (!talking()) mute(true)                       // щоразу пікати не треба
            recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "uk-UA")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                if (offline) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
            main.postDelayed(loud, 1500)                     // якщо служба не відповість, звук усе одно повернеться
        }

        private fun again(ms: Long) {
            if (!alive) return
            main.removeCallbacks(begin)
            main.postDelayed(begin, ms)
        }

        private fun mute(on: Boolean) {
            if (!on) main.removeCallbacks(loud)
            if (on == muted) return
            try {
                sound.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
                muted = on
            } catch (_: SecurityException) {
                // режим «Не турбувати»: нехай пікає
            }
        }

        fun close() {
            alive = false
            main.removeCallbacks(begin)
            main.removeCallbacks(guard)
            mute(false)
            recognizer.destroy()
        }

        override fun onReadyForSpeech(p: Bundle?) {
            lastMs = System.currentTimeMillis()
            main.removeCallbacks(loud)
            main.postDelayed(loud, 250)
            if (!told) onState("Слухаю")
            told = true
        }

        override fun onRmsChanged(db: Float) {
            lastMs = System.currentTimeMillis()
            onLevel(((db + 2) / 12).coerceIn(0f, 1f))
        }

        private fun words(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.filter { it.isNotBlank() } ?: emptyList()

        override fun onPartialResults(b: Bundle?) {
            lastMs = System.currentTimeMillis()
            val w = words(b)
            if (!alive || w.isEmpty()) return
            if (!stopped && w.any { Commands.isStop(it) }) {
                stopped = true                               // СТОП не чекає кінця фрази
                onStop()
            } else if (!stopped) onPartial(w[0])
        }

        override fun onResults(b: Bundle?) {
            lastMs = System.currentTimeMillis()
            val w = words(b)
            if (!alive) return
            val already = stopped
            again(60)
            if (w.isEmpty() || already) return
            if (w.any { Commands.isStop(it) }) onStop() else if (!talking()) onText(w)
        }

        override fun onError(code: Int) {
            lastMs = System.currentTimeMillis()
            if (!alive) return
            when (code) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> again(100)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    recognizer.cancel()
                    again(700)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    onState("Google не має дозволу на мікрофон. Налаштування телефона → Програми → Google → Дозволи → Мікрофон")
                    again(10_000)
                }
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                    onState(if (offline) "Google просить інтернет: українську для роботи без нього ще не завантажено" else "Нема зв'язку з Google. Перевір інтернет")
                    again(4000)
                }
                12, 13 -> {                                  // мова не підтримується або ще не завантажена
                    onState("У Google на цьому телефоні нема української" + if (offline) " для роботи без інтернету" else "")
                    again(10_000)
                }
                else -> {
                    onState("Google: помилка $code, пробую ще")
                    again(1500)
                }
            }
        }

        override fun onBeginningOfSpeech() {}
        override fun onBufferReceived(p: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(type: Int, p: Bundle?) {}
    }

    private inner class Ear(@Volatile var phrases: List<String>) : Thread("ear") {
        @Volatile var alive = true

        @SuppressLint("MissingPermission")
        override fun run() {
            var model: Model? = null
            var commands: Recognizer? = null
            var free: Recognizer? = null
            var mic: AudioRecord? = null
            try {
                tell("Готую розпізнавання...")
                model = Model(modelDir.path)
                val words = knownWords()
                val block = RATE / 10
                val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), block * 8)
                mic = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size
                )
                if (mic.state != AudioRecord.STATE_INITIALIZED) throw IOException("мікрофон зайнятий")
                mic.startRecording()
                tell("Слухаю")
                val any = anyWords
                var levelMs = 0L
                var used: List<String>? = null
                var wasFree = false
                var stopped = false
                var shown = ""
                val buffer = ShortArray(block)
                while (alive) {
                    val n = mic.read(buffer, 0, buffer.size)
                    if (n <= 0) throw IOException("мікрофон замовк")
                    val now = System.currentTimeMillis()
                    if (now - levelMs > 150) {
                        levelMs = now
                        var top = 0
                        for (q in 0 until n) top = maxOf(top, Math.abs(buffer[q].toInt()))
                        // шкала вуха: від тихої кімнати до голосу поруч
                        val loud = if (top < 30) 0f else (Math.log10(top / 30.0) / 2.6).toFloat().coerceIn(0f, 1f)
                        main.post { if (alive) onLevel(loud) }
                    }
                    if (used !== phrases) {
                        used = phrases
                        commands?.close()
                        commands = Recognizer(model, RATE.toFloat(), json(used, words))
                    }
                    val isFree = (freeSpeech || any) && !talking()
                    if (isFree && free == null) free = Recognizer(model, RATE.toFloat())
                    val r = (if (isFree) free else commands) ?: continue
                    if (isFree != wasFree) {
                        r.reset()
                        wasFree = isFree
                    }
                    if (r.acceptWaveForm(buffer, n)) {
                        val text = JSONObject(r.result).optString("text")
                        val already = stopped
                        stopped = false
                        if (text.isNotBlank()) hear(text, already)
                    } else if (!stopped) {
                        val part = JSONObject(r.partialResult).optString("partial")
                        if (Commands.isStop(part)) {
                            stopped = true                 // решту цієї фрази вже не виконуємо
                            main.post { if (alive) onStop() }
                        } else if (part != shown) {
                            shown = part
                            if (part.isNotBlank()) main.post { if (alive) onPartial(part) }
                        }
                    }
                }
            } catch (e: Throwable) {                       // бібліотека рідна: бувають і не Exception
                if (alive) main.post {
                    if (ear === this) ear = null
                    onState("Голос не працює: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                try {
                    mic?.stop()
                } catch (_: IllegalStateException) {
                }
                mic?.release()
                commands?.close()
                free?.close()
                model?.close()
            }
        }

        private fun hear(text: String, already: Boolean) {
            val echo = talking()
            main.post {
                if (!alive) return@post
                // поки робот говорить, він чує сам себе: тоді діє лише СТОП
                if (Commands.isStop(text)) {
                    if (!already) onStop()
                } else if (!echo && !already) onText(listOf(text))
            }
        }

        private fun knownWords(): Set<String>? {
            val f = File(modelDir, "graph/words.txt")
            return if (!f.exists()) null else f.useLines { l -> l.map { it.substringBefore(' ') }.toHashSet() }
        }

        /** Фраза з невідомим моделі словом лише заважала б: прибираємо її. */
        private fun json(list: List<String>, words: Set<String>?): String {
            if (words == null) return JSONArray(list + "[unk]").toString()
            // апостроф у словнику моделі може бути іншим знаком
            fun known(w: String) = listOf("'", "’", "ʼ", "`").map { w.replace("'", it) }.firstOrNull { it in words }
            val good = list.mapNotNull { p ->
                val all = p.split(" ").map { known(it) }
                if (null in all) null else all.joinToString(" ")
            }
            val strange = names.filter { known(it) == null }
            if (strange.size == names.size) tell("Модель не знає імені «${strange.joinToString()}» і ніколи його не почує. Дай роботу інше ім'я")
            return JSONArray(good + "[unk]").toString()
        }
    }

    // ==================== Говоримо ====================

    private val voiceFile = File(context.filesDir, "voice-uk.onnx")
    private var piper: RobotVoice? = null

    /** Завантажені голоси робота є на телефоні. */
    val hasVoices get() = voiceFile.length() > RobotVoice.LEAST

    /** Яким голосом говорити; null - голос телефона. */
    var who: RobotVoice.Who?
        get() = prefs.getString("who", null)?.let { s -> RobotVoice.Who.values().firstOrNull { it.name == s } }.takeIf { hasVoices }
        set(v) {
            prefs.edit().putString("who", v?.name).apply()
            tts?.stop()
            piper?.stop()
            speakingUntil = 0
            openMouth()
        }

    /** Один файл на всі три голоси. done(null) - готово, інакше - що не так. */
    fun downloadVoices(done: (String?) -> Unit) {
        if (downloading) return
        downloading = true
        thread(name = "voices") {
            val part = File(context.cacheDir, "voice.part")
            var problem: String? = null
            try {
                fetch(RobotVoice.ADDRESS, part, "Завантажую голоси")
                if (part.length() < RobotVoice.LEAST) throw IOException("файл неповний")
                part.copyTo(voiceFile, true)
            } catch (e: Exception) {
                problem = "Голоси не завантажились: ${e.message ?: "нема інтернету"}"
            }
            part.delete()
            main.post {
                downloading = false
                onState(problem ?: "Голоси готові")
                done(problem)
            }
        }
    }

    fun deleteVoices() {
        who = null
        piper?.close()
        piper = null
        voiceFile.delete()
    }

    /** Чи є чим говорити українською. */
    val canSpeak get() = who != null || hasUkrainian

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var waiting: String? = null
    @Volatile private var speakingUntil = 0L
    @Volatile private var spokenMs = 5000L

    /** false - на телефоні нема українського голосу. */
    var hasUkrainian = true
        private set

    private fun talking() = System.currentTimeMillis() < speakingUntil

    fun openMouth() {
        if (who != null) {
            if (piper == null) piper = RobotVoice(voiceFile).also { it.warm() }
            return
        }
        openPhone()
    }

    private fun openPhone() {
        if (tts != null) return
        tts = TextToSpeech(context) { status ->
            main.post {
                val t = tts ?: return@post
                hasUkrainian = status == TextToSpeech.SUCCESS && t.setLanguage(Locale("uk", "UA")) >= TextToSpeech.LANG_AVAILABLE
                ttsReady = status == TextToSpeech.SUCCESS
                waiting?.let { byPhone(it) }
                waiting = null
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {
                speakingUntil = System.currentTimeMillis() + spokenMs
            }

            override fun onDone(id: String?) {
                speakingUntil = System.currentTimeMillis() + TAIL_MS
            }

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = onDone(id)

            override fun onStop(id: String?, interrupted: Boolean) = onDone(id)
        })
    }

    /** Те, що скаже, але без наказів зупинитись: робот почув би сам себе. */
    private fun quiet(text: String) = text.split(" ").filterNot { Commands.isStop(it) }.joinToString(" ")

    fun say(text: String) {
        if (!answer) return
        val w = who
        if (w != null) {
            val clean = quiet(text)
            if (clean.isBlank()) return
            openMouth()
            // поки рахує перше речення, вже не слухаємо
            speakingUntil = System.currentTimeMillis() + 4000
            piper?.say(clean, w, rate, pitch, volume, { ms -> speakingUntil = maxOf(speakingUntil, System.currentTimeMillis()) + ms }) { problem ->
                speakingUntil = System.currentTimeMillis() + TAIL_MS
                if (problem != null) main.post {
                    onState("Голос не заговорив: $problem")
                    byPhone(clean)                           // мовчати гірше, ніж говорити іншим голосом
                }
            }
            return
        }
        byPhone(text)
    }

    /** Голос самого телефона. */
    private fun byPhone(text: String) {
        val t = tts
        if (t == null || !ttsReady) {
            waiting = text
            openPhone()
            return
        }
        if (!hasUkrainian) return
        val clean = quiet(text)
        if (clean.isBlank()) return
        t.setSpeechRate(rate / 100f)
        t.setPitch(pitch / 100f)
        // якщо рушій не повідомить про кінець, усе одно почнемо слухати, щойно мав би договорити
        spokenMs = 2000L + clean.length * 110L * 100 / rate
        speakingUntil = System.currentTimeMillis() + spokenMs
        val b = Bundle()
        b.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume / 100f)
        if (t.speak(clean, TextToSpeech.QUEUE_FLUSH, b, "say") != TextToSpeech.SUCCESS) speakingUntil = 0
    }

    fun close() {
        stopListening()
        tts?.shutdown()
        tts = null
        ttsReady = false
        piper?.close()
        piper = null
    }
}
