package com.example.gyroremote

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** Короткі сигнали. Коди - високим тоном, парктронік - низьким, щоб не сплутати. */
class Beeper {
    private companion object {
        const val RATE = 22050
        const val HIGH = 2100.0
        const val LOW = 700.0
        const val MID = 1200.0
    }

    private val worker = Executors.newSingleThreadExecutor()

    /** 2-5 сигналів по 0,15 с. Коди 4 і 5 звучать як будильник: їх чути й при тихому звуці. */
    fun code(beeps: Int) = play(List(beeps) { HIGH to 150 }, beeps >= 4)

    fun countdown() = play(listOf(MID to 90))
    fun go() = play(listOf(MID to 90, 1600.0 to 140))
    fun done() = play(listOf(1000.0 to 110, 1300.0 to 110, 1700.0 to 180))
    fun failed() = play(listOf(900.0 to 180, 600.0 to 260))
    fun park() = play(listOf(LOW to 80))
    fun heard() = play(listOf(1500.0 to 50))

    private fun play(tones: List<Pair<Double, Int>>, loud: Boolean = false) {
        try {
            worker.execute { sound(tones, loud) }
        } catch (_: RejectedExecutionException) {
            // екран уже закрито
        }
    }

    private fun sound(tones: List<Pair<Double, Int>>, loud: Boolean) {
        val gap = RATE * 110 / 1000
        val pcm = ShortArray(tones.sumOf { RATE * it.second / 1000 + gap })
        var at = 0
        for ((hz, ms) in tones) {
            val n = RATE * ms / 1000
            for (i in 0 until n) {
                // плавні краї, інакше динамік клацає
                val edge = min(1.0, min(i, n - i) / 120.0)
                pcm[at + i] = (sin(2 * PI * hz * i / RATE) * 26000 * edge).toInt().toShort()
            }
            at += n + gap
        }
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(if (loud) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC).build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(pcm.size * 1000L / RATE + 30)
            track.release()
        } catch (_: RuntimeException) {
            // без звуку їхати можна
        } catch (_: InterruptedException) {
        }
    }

    fun close() {
        worker.shutdownNow()
    }
}
