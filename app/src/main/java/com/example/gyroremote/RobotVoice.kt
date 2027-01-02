package com.example.gyroremote

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Голоси, які рахує сам телефон, без інтернету й без голосів Android. Модель Piper «ukrainian_tts»
 * знає три голоси, дані для неї - CC0.
 */
class RobotVoice(private val model: File) {
    enum class Who(val title: String, val number: Long) {
        LADA("👩 Лада", 0), MYKYTA("👨 Микита", 1), TETIANA("👩 Тетяна", 2)
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val order = AtomicInteger()
    private var session: OrtSession? = null                  // лише в потоці worker
    @Volatile private var track: AudioTrack? = null

    /** Готує модель заздалегідь: перший раз це кілька секунд. */
    fun warm() = worker.execute {
        try {
            open()
        } catch (_: Throwable) {
            // скаже про це, коли попросять говорити
        }
    }

    private fun open(): OrtSession = session ?: OrtEnvironment.getEnvironment().createSession(model.path, OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(2)                              // решта ядер - камері
    }).also { session = it }

    /**
     * Каже текст; попередній обриває. Усе викликається в робочому потоці: start(мс) - речення
     * залунало й триватиме стільки, done(null) - договорив, done(помилка) - не вийшло.
     */
    fun say(text: String, who: Who, rate: Int, pitch: Int, volume: Int, start: (Long) -> Unit, done: (String?) -> Unit) {
        val my = order.incrementAndGet()
        hush()
        worker.execute {
            if (my != order.get()) return@execute
            var problem: String? = null
            var t: AudioTrack? = null
            try {
                val s = open()
                var written = 0
                for (part in Spoken.sentences(text)) {
                    if (my != order.get()) break
                    val sound = voice(s, part, who, rate)
                    if (my != order.get()) break
                    if (t == null) t = speaker(pitch, volume).also { track = it; it.play() }
                    start(sound.size * 1000L / RATE + 300)
                    var i = 0
                    while (i < sound.size && my == order.get()) {
                        val n = t.write(sound, i, minOf(4096, sound.size - i))
                        if (n <= 0) break
                        i += n
                    }
                    written += i
                }
                // коротке слово не заповнює буфер, а неповний телефон не починає грати: доливаємо тиші
                if (t != null && my == order.get()) ShortArray(t.bufferSizeInFrames + 16).let { t.write(it, 0, it.size) }
                // дочекатись, поки долунає те, що вже в черзі
                val until = System.currentTimeMillis() + 3000
                while (t != null && my == order.get() && t.playbackHeadPosition < written && System.currentTimeMillis() < until) Thread.sleep(30)
            } catch (e: Throwable) {                         // бібліотека рідна: бувають і не Exception
                problem = e.message ?: e.javaClass.simpleName
            } finally {
                track = null
                try {
                    t?.release()
                } catch (_: Exception) {
                }
            }
            if (my == order.get()) done(problem)
        }
    }

    private fun voice(s: OrtSession, text: String, who: Who, rate: Int): ShortArray {
        val env = OrtEnvironment.getEnvironment()
        val ids = Spoken.signs(text)
        val scales = floatArrayOf(0.667f, 100f / rate.coerceIn(50, 200), 0.8f)
        val input = mapOf(
            "input" to OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong())),
            "input_lengths" to OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(ids.size.toLong())), longArrayOf(1)),
            "scales" to OnnxTensor.createTensor(env, FloatBuffer.wrap(scales), longArrayOf(3)),
            "sid" to OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(who.number)), longArrayOf(1))
        )
        try {
            s.run(input).use { r ->
                val b = (r.get(0) as OnnxTensor).floatBuffer
                val f = FloatArray(b.remaining())
                b.get(f)
                // голоси записані з різною гучністю: вирівнюємо
                val top = f.maxOfOrNull { abs(it) } ?: 0f
                val k = 29000f / maxOf(top, 0.05f)
                val pause = RATE / 6
                return ShortArray(f.size + pause) { if (it < f.size) (f[it] * k).toInt().toShort() else 0 }
            }
        } finally {
            input.values.forEach { it.close() }
        }
    }

    private fun speaker(pitch: Int, volume: Int): AudioTrack {
        val size = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(Spoken.buffer(size, RATE)).setTransferMode(AudioTrack.MODE_STREAM).build().apply {
                setVolume(volume / 100f)
                if (pitch != 100) try {
                    playbackParams = PlaybackParams().setPitch(pitch / 100f).setSpeed(1f)
                } catch (_: Exception) {
                    // телефон не вміє міняти висоту: нехай звучить як є
                }
            }
    }

    /** Замовкнути негайно. */
    fun hush() {
        try {
            track?.pause()
            track?.flush()
        } catch (_: IllegalStateException) {
        }
    }

    fun stop() {
        order.incrementAndGet()
        hush()
    }

    fun close() {
        stop()
        worker.execute {
            try {
                session?.close()
            } catch (_: Exception) {
            }
            session = null
        }
        worker.shutdown()
    }

    companion object {
        const val RATE = 22050
        const val ADDRESS = "https://huggingface.co/rhasspy/piper-voices/resolve/main/uk/uk_UA/ukrainian_tts/medium/uk_UA-ukrainian_tts-medium.onnx"
        const val MEGABYTES = 77
        const val LEAST = 70_000_000L                        // менший файл - недозавантажений
    }
}
