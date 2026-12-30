package com.jarvis.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional ultra-realistic AI voice backend powered by ElevenLabs (`eleven_flash_v2_5`).
 * Writes streamed MP3 audio to cache and plays it cleanly via MediaPlayer.
 * Any failure returns Result.failure so the caller can seamlessly fall back to Android TTS.
 */
class ElevenLabsClient(private val context: Context) {

    private var mediaPlayer: MediaPlayer? = null

    suspend fun synthesizeToCache(
        apiKey: String,
        voiceId: String,
        text: String,
        speed: Float
    ): Result<File> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val cleanVoiceId = voiceId.trim().ifBlank { DEFAULT_VOICE_ID }
        if (cleanKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("ElevenLabs API key empty"))
        }
        if (text.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Empty speech text"))
        }

        val url = URL("https://api.elevenlabs.io/v1/text-to-speech/$cleanVoiceId?output_format=mp3_44100_128")
        var conn: HttpURLConnection? = null
        try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("xi-api-key", cleanKey)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "audio/mpeg")
            }

            val clampedSpeed = speed.coerceIn(0.7f, 1.2f)
            val payload = JSONObject().apply {
                put("text", text)
                put("model_id", MODEL_ID)
                put(
                    "voice_settings",
                    JSONObject().apply {
                        put("stability", 0.56)
                        put("similarity_boost", 0.78)
                        put("style", 0.15)
                        put("use_speaker_boost", true)
                        put("speed", clampedSpeed.toDouble())
                    }
                )
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                return@withContext Result.failure(
                    RuntimeException("ElevenLabs HTTP $code${if (errBody.isNotBlank()) ": ${errBody.take(120)}" else ""}")
                )
            }

            val outFile = File(context.cacheDir, "jarvis_elevenlabs_tts.mp3")
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            }

            if (!outFile.exists() || outFile.length() < 128L) {
                return@withContext Result.failure(RuntimeException("ElevenLabs returned empty audio"))
            }

            Result.success(outFile)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    fun playAudioFile(
        audioFile: File,
        onStart: () -> Unit,
        onComplete: () -> Unit,
        onError: () -> Unit
    ) {
        stop()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(audioFile.absolutePath)
                setOnPreparedListener { player ->
                    onStart()
                    player.start()
                }
                setOnCompletionListener {
                    stop()
                    onComplete()
                }
                setOnErrorListener { _, _, _ ->
                    stop()
                    onError()
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (_: Exception) {
            stop()
            onError()
        }
    }

    fun stop() {
        try {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) {
                    mp.stop()
                }
                mp.reset()
                mp.release()
            }
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    companion object {
        const val MODEL_ID = "eleven_flash_v2_5"
        const val DEFAULT_VOICE_ID = "JBFqnCBsd6RMkjVDRZzb" // George — deep British male
    }
}
