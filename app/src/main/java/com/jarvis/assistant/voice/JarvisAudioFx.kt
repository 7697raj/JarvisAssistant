package com.jarvis.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import com.jarvis.assistant.data.JarvisPrefs
import kotlin.math.PI
import kotlin.math.sin

/**
 * Generates subtle, click-free sci-fi chimes using AudioTrack sine harmonics
 * (with ToneGenerator fallback). Respects the user's sound effects toggle.
 */
object JarvisAudioFx {

    private const val SAMPLE_RATE = 44100
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Rising crystalline activation chime played when JARVIS wakes up or starts listening.
     */
    fun playWakeChime(context: Context) {
        if (!JarvisPrefs(context).soundEffectsEnabled) return
        Thread {
            val ok = playDualToneSequence(
                notes = listOf(
                    ToneNote(freqHz = 587.33, harmonicHz = 1174.66, durationMs = 75, gain = 0.16),
                    ToneNote(freqHz = 880.00, harmonicHz = 1760.00, durationMs = 110, gain = 0.14)
                )
            )
            if (!ok) {
                playFallbackTone(ToneGenerator.TONE_PROP_ACK, 140)
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Calm confirming harmonic ping played when processing completes.
     */
    fun playCompleteChime(context: Context) {
        if (!JarvisPrefs(context).soundEffectsEnabled) return
        Thread {
            val ok = playDualToneSequence(
                notes = listOf(
                    ToneNote(freqHz = 783.99, harmonicHz = 1567.98, durationMs = 60, gain = 0.11),
                    ToneNote(freqHz = 1046.50, harmonicHz = 2093.00, durationMs = 85, gain = 0.10)
                )
            )
            if (!ok) {
                playFallbackTone(ToneGenerator.TONE_PROP_BEEP, 90)
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private data class ToneNote(
        val freqHz: Double,
        val harmonicHz: Double,
        val durationMs: Int,
        val gain: Double
    )

    private fun playDualToneSequence(notes: List<ToneNote>): Boolean {
        return try {
            val totalSamples = notes.sumOf { (SAMPLE_RATE * (it.durationMs / 1000.0)).toInt() }
            val pcm = ShortArray(totalSamples)
            var offset = 0

            for (note in notes) {
                val count = (SAMPLE_RATE * (note.durationMs / 1000.0)).toInt()
                val fadeSamples = (SAMPLE_RATE * 0.012).toInt().coerceAtMost(count / 3)
                for (i in 0 until count) {
                    val t = i.toDouble() / SAMPLE_RATE
                    val env = when {
                        i < fadeSamples -> i.toDouble() / fadeSamples
                        i > count - fadeSamples -> (count - i).toDouble() / fadeSamples
                        else -> 1.0
                    }
                    val fundamental = sin(2.0 * PI * note.freqHz * t)
                    val overtone = sin(2.0 * PI * note.harmonicHz * t) * 0.25
                    val sample = (fundamental + overtone) * env * note.gain * Short.MAX_VALUE
                    pcm[offset + i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                offset += count
            }

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = (pcm.size * 2).coerceAtLeast(minBuf)

            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.write(pcm, 0, pcm.size)
            track.play()

            val totalMs = notes.sumOf { it.durationMs }.toLong()
            Thread.sleep(totalMs + 90L)
            track.stop()
            track.release()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun playFallbackTone(toneType: Int, durationMs: Int) {
        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            toneGen.startTone(toneType, durationMs)
            mainHandler.postDelayed({
                try {
                    toneGen.release()
                } catch (_: Exception) {
                }
            }, durationMs + 150L)
        } catch (_: Exception) {
        }
    }
}
