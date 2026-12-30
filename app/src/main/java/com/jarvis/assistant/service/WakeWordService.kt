package com.jarvis.assistant.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.R
import com.jarvis.assistant.data.JarvisPrefs

/**
 * Toggleable Foreground Service that keeps listening in the background via Android's
 * SpeechRecognizer for "Jarvis", "जार्विस", and close Hindi/English phonetic matches.
 * Plays a short activation tone, brings MainActivity to the foreground, and hands off
 * cleanly so the HUD starts listening immediately.
 */
class WakeWordService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: JarvisPrefs
    private var speechRecognizer: SpeechRecognizer? = null
    private var isPausedForHud = false
    private var isDestroyedFlag = false
    private var isListeningActive = false
    private var lastTriggerMs = 0L

    private val restartRunnable = Runnable {
        if (!isDestroyedFlag && !isPausedForHud) {
            startListeningCycle()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = JarvisPrefs(this)
        isRunning = true
        promoteToForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs.wakeWordEnabled = false
                stopListeningInternal()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                isPausedForHud = true
                handler.removeCallbacks(restartRunnable)
                stopListeningInternal()
                updateNotification("HUD Active — mic handed over")
                return START_STICKY
            }

            ACTION_RESUME -> {
                isPausedForHud = false
                updateNotification(getString(R.string.notif_text))
                scheduleRestart(350L)
                return START_STICKY
            }

            else -> {
                isPausedForHud = false
                promoteToForeground()
                scheduleRestart(250L)
                return START_STICKY
            }
        }
    }

    private fun promoteToForeground() {
        val notification = buildForegroundNotification(getString(R.string.notif_text))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID_FOREGROUND, notification, type)
        } else {
            startForeground(NOTIF_ID_FOREGROUND, notification)
        }
    }

    private fun buildForegroundNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        val openPending = PendingIntent.getActivity(
            this, 100, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, WakeWordService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 101, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, JarvisApp.CHANNEL_WAKE_WORD)
            .setSmallIcon(R.drawable.ic_jarvis_notif)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setColor(0xFF00E5FF.toInt())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.notif_action_open), openPending)
            .addAction(0, getString(R.string.notif_action_stop), stopPending)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID_FOREGROUND, buildForegroundNotification(text))
    }

    private fun scheduleRestart(delayMs: Long) {
        if (isDestroyedFlag || isPausedForHud) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs)
    }

    private fun startListeningCycle() {
        if (isDestroyedFlag || isPausedForHud || isListeningActive) return

        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            updateNotification("Microphone permission required")
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateNotification("SpeechRecognizer unavailable on device")
            return
        }

        try {
            destroyRecognizer()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(wakeListener)
            }

            val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, prefs.languageTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
            }

            isListeningActive = true
            speechRecognizer?.startListening(recognizerIntent)
        } catch (_: Exception) {
            isListeningActive = false
            scheduleRestart(1400L)
        }
    }

    private val wakeListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            isListeningActive = false
        }

        override fun onError(error: Int) {
            isListeningActive = false
            val backoff = when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1200L
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 5000L
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> 2000L
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 250L
                else -> 750L
            }
            scheduleRestart(backoff)
        }

        override fun onResults(results: Bundle?) {
            isListeningActive = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val triggered = checkForWakeWord(matches, isFinal = true)
            if (!triggered) {
                scheduleRestart(250L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            checkForWakeWord(matches, isFinal = false)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun checkForWakeWord(candidates: List<String>, isFinal: Boolean): Boolean {
        if (candidates.isEmpty()) return false
        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < 2800L) return false

        for (candidate in candidates) {
            val matched = findWakeWordMatch(candidate) ?: continue

            lastTriggerMs = now
            // Extract optional trailing command spoken right after the wake word
            val trailingCommand = if (isFinal) {
                val lower = candidate.lowercase()
                val idx = lower.indexOf(matched)
                if (idx >= 0) {
                    candidate.substring(idx + matched.length)
                        .trim(' ', ',', '.', '?', '!', '।', '-', ':')
                } else {
                    ""
                }
            } else {
                ""
            }

            isPausedForHud = true
            handler.removeCallbacks(restartRunnable)
            stopListeningInternal()
            playActivationTone()
            launchJarvisHud(trailingCommand)
            return true
        }
        return false
    }

    private fun findWakeWordMatch(text: String): String? {
        val lower = text.lowercase().trim()
        if (lower.isEmpty()) return null

        // Direct substring match against English + Hindi phonetic variants
        WAKE_WORDS.firstOrNull { lower.contains(it) }?.let { return it }

        // Handle split transcriptions like "jar vis", "jar viz", "जार विस"
        val collapsed = lower.replace(Regex("[\\s.,!?।\\-]+"), "")
        if (COLLAPSED_WAKE_WORDS.any { collapsed.contains(it) }) {
            return lower
        }
        return null
    }

    private fun playActivationTone() {
        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 85)
            toneGen.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            handler.postDelayed({
                try {
                    toneGen.release()
                } catch (_: Exception) {
                }
            }, 300L)
        } catch (_: Exception) {
            // Audio stream unavailable or muted; proceed seamlessly
        }
    }

    private fun launchJarvisHud(initialCommand: String) {
        acquireBriefWakeLock()

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(MainActivity.EXTRA_WAKE_TRIGGERED, true)
            if (initialCommand.isNotBlank()) {
                putExtra(MainActivity.EXTRA_INITIAL_COMMAND, initialCommand)
            }
        }

        // High-priority full-screen intent notification ensures wake works even on Android 10+
        val fullScreenPending = PendingIntent.getActivity(
            this, 200, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alertNotif = NotificationCompat.Builder(this, JarvisApp.CHANNEL_WAKE_TRIGGER)
            .setSmallIcon(R.drawable.ic_jarvis_notif)
            .setContentTitle("JARVIS Activated")
            .setContentText(
                if (initialCommand.isNotBlank()) initialCommand else "Listening for your command, sir…"
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setFullScreenIntent(fullScreenPending, true)
            .setContentIntent(fullScreenPending)
            .setTimeoutAfter(4500L)
            .build()

        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID_TRIGGER, alertNotif)

        try {
            startActivity(launchIntent)
        } catch (_: Exception) {
            // Notification full-screen intent fallback is already posted
        }
    }

    private fun acquireBriefWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "jarvis:WakeWordLock"
            )
            wl.acquire(4_500L)
        } catch (_: Exception) {
            // Ignore on restricted OEM devices
        }
    }

    private fun stopListeningInternal() {
        isListeningActive = false
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    override fun onDestroy() {
        isDestroyedFlag = true
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        stopListeningInternal()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.jarvis.assistant.action.START_WAKE"
        const val ACTION_STOP = "com.jarvis.assistant.action.STOP_WAKE"
        const val ACTION_PAUSE = "com.jarvis.assistant.action.PAUSE_WAKE"
        const val ACTION_RESUME = "com.jarvis.assistant.action.RESUME_WAKE"

        private const val NOTIF_ID_FOREGROUND = 1001
        private const val NOTIF_ID_TRIGGER = 1002

        private val WAKE_WORDS = listOf(
            // English & close phonetic transcriptions
            "jarvis",
            "jarvish",
            "jarves",
            "jarvas",
            "jarviss",
            "jarvies",
            "jarviz",
            "jervis",
            "jervish",
            "harvis",
            "charvis",
            "sarvis",
            "garvis",
            "jaavis",
            "jabis",
            "jar vis",
            "jar viz",
            "jar vish",
            // Hindi Devanagari & close phonetic spellings
            "जार्विस",
            "जर्विस",
            "जारवीस",
            "जारविस",
            "जरविस",
            "जार्बिस",
            "जाविस",
            "जारविश",
            "जर्विश",
            "जार्वेस",
            "जर्वेस",
            "जार्वस",
            "जॉर्विस",
            "जॉरविस",
            "जारबीस",
            "जार विस",
            "जर विस"
        )

        private val COLLAPSED_WAKE_WORDS = listOf(
            "jarvis",
            "jarvish",
            "jarves",
            "jarviz",
            "jervis",
            "harvis",
            "जार्विस",
            "जर्विस",
            "जारविस",
            "जारवीस",
            "जार्बिस"
        )

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun pause(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_PAUSE
            }
            context.startService(intent)
        }

        fun resume(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_RESUME
            }
            context.startService(intent)
        }
    }
}
