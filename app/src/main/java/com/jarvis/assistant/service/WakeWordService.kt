package com.jarvis.assistant.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.R
import com.jarvis.assistant.data.JarvisPrefs
import com.jarvis.assistant.voice.JarvisAudioFx
import com.jarvis.assistant.voice.JarvisVoicePicker
import java.util.Locale
import kotlin.math.abs

/**
 * Foreground Service keeping JARVIS alive across other apps:
 * - Listens in background for "Jarvis" / "जार्विस" & phonetic variants
 * - Cleanly recreates SpeechRecognizer on ERROR_SERVER_DISCONNECTED (11) with 400ms retry
 * - Displays a movable floating JARVIS indicator bubble (SYSTEM_ALERT_WINDOW) when over other apps
 * - Executes the mandatory voice confirmation flow over WhatsApp (8-second timeout, strict yes/no)
 *   before triggering JarvisAccessibilityService to click Send
 */
class WakeWordService : Service(), TextToSpeech.OnInitListener {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: JarvisPrefs
    private var speechRecognizer: SpeechRecognizer? = null
    private var serviceTts: TextToSpeech? = null
    private var serviceTtsReady = false
    private var pendingSpeakAction: (() -> Unit)? = null

    private var isPausedForHud = false
    private var isDestroyedFlag = false
    private var isListeningActive = false
    private var lastTriggerMs = 0L

    // Floating bubble overlay
    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    // Mandatory WhatsApp voice confirmation state
    private var confirmingWhatsApp = false
    private var confirmRecipient = ""
    private var confirmMessage = ""
    private var confirmDecisionMade = false

    private val restartRunnable = Runnable {
        if (!isDestroyedFlag && !isPausedForHud && !confirmingWhatsApp) {
            startWakeListeningCycle()
        }
    }

    private val confirmTimeoutRunnable = Runnable {
        if (confirmingWhatsApp && !confirmDecisionMade) {
            finishWhatsAppConfirmation(
                approved = false,
                reason = "समय समाप्त, मैसेज नहीं भेजा गया सर।"
            )
        }
    }

    private val confirmStartListenFallback = Runnable {
        if (confirmingWhatsApp && !confirmDecisionMade && !isListeningActive) {
            beginConfirmationListening()
        }
    }

    private val confirmRetryListenRunnable = Runnable {
        if (confirmingWhatsApp && !confirmDecisionMade) {
            startConfirmationRecognizer()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = JarvisPrefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        serviceTts = TextToSpeech(this, this)
        isRunning = true
        promoteToForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs.wakeWordEnabled = false
                cancelWhatsAppState()
                removeFloatingBubble()
                stopListeningInternal()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                // Only pause wake-word if we aren't actively running WhatsApp voice confirmation
                if (!confirmingWhatsApp) {
                    isPausedForHud = true
                    handler.removeCallbacks(restartRunnable)
                    stopListeningInternal()
                    removeFloatingBubble()
                    updateNotification("HUD Active — mic handed over")
                }
                return START_STICKY
            }

            ACTION_RESUME -> {
                if (!confirmingWhatsApp) {
                    isPausedForHud = false
                    updateNotification(getString(R.string.notif_text))
                    showOrUpdateBubble(BUBBLE_CYAN)
                    scheduleWakeRestart(400L)
                }
                return START_STICKY
            }

            ACTION_CONFIRM_WHATSAPP -> {
                val recipient = intent.getStringExtra(EXTRA_WA_RECIPIENT).orEmpty().trim()
                val message = intent.getStringExtra(EXTRA_WA_MESSAGE).orEmpty().trim()
                if (recipient.isNotBlank() && message.isNotBlank()) {
                    promoteToForeground()
                    startWhatsAppConfirmationFlow(recipient, message)
                }
                return START_STICKY
            }

            else -> {
                isPausedForHud = false
                promoteToForeground()
                showOrUpdateBubble(BUBBLE_CYAN)
                scheduleWakeRestart(300L)
                return START_STICKY
            }
        }
    }

    // ---- Mandatory WhatsApp Voice Confirmation Flow ----

    private fun startWhatsAppConfirmationFlow(recipient: String, message: String) {
        handler.removeCallbacks(restartRunnable)
        handler.removeCallbacks(confirmTimeoutRunnable)
        handler.removeCallbacks(confirmStartListenFallback)
        handler.removeCallbacks(confirmRetryListenRunnable)
        stopListeningInternal()

        isPausedForHud = false
        confirmingWhatsApp = true
        confirmDecisionMade = false
        confirmRecipient = recipient
        confirmMessage = message

        showOrUpdateBubble(BUBBLE_AMBER)
        updateNotification("Confirm WhatsApp send to $recipient (हाँ / ना)…")

        val prompt = "क्या मैं $recipient को यह मैसेज भेज दूँ: $message? हाँ या ना बोलें।"

        // Give WhatsApp ~950ms to finish bringing the pre-filled chat on screen before asking
        handler.postDelayed({
            if (!confirmingWhatsApp || confirmDecisionMade || isDestroyedFlag) return@postDelayed
            speakPromptThenListen(prompt)
        }, 950L)
    }

    private fun speakPromptThenListen(prompt: String) {
        val speakAction = {
            if (confirmingWhatsApp && !confirmDecisionMade && !isDestroyedFlag) {
                configureServiceTts(prompt)
                val utteranceId = UTTERANCE_WA_PROMPT
                // Safety fallback: if TTS callback never fires within 9s, start listening anyway
                handler.postDelayed(confirmStartListenFallback, 9_000L)
                serviceTts?.speak(prompt, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            }
        }

        if (serviceTtsReady) {
            speakAction()
        } else {
            pendingSpeakAction = speakAction
            // Fallback in case TTS takes too long to initialize
            handler.postDelayed(confirmStartListenFallback, 2_500L)
        }
    }

    private fun beginConfirmationListening() {
        if (!confirmingWhatsApp || confirmDecisionMade || isDestroyedFlag) return
        handler.removeCallbacks(confirmStartListenFallback)
        showOrUpdateBubble(BUBBLE_GREEN)
        JarvisAudioFx.playWakeChime(this)

        // Strict 8-second confirmation deadline
        handler.removeCallbacks(confirmTimeoutRunnable)
        handler.postDelayed(confirmTimeoutRunnable, CONFIRM_TIMEOUT_MS)

        startConfirmationRecognizer()
    }

    private fun startConfirmationRecognizer() {
        if (!confirmingWhatsApp || confirmDecisionMade || isDestroyedFlag) return
        if (!hasMicPermission() || !SpeechRecognizer.isRecognitionAvailable(this)) {
            finishWhatsAppConfirmation(false, "माइक्रोफ़ोन उपलब्ध नहीं है, मैसेज नहीं भेजा गया सर।")
            return
        }

        try {
            stopListeningInternal()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(confirmListener)
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            }
            isListeningActive = true
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            isListeningActive = false
            handler.postDelayed(confirmRetryListenRunnable, 400L)
        }
    }

    private val confirmListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            isListeningActive = false
        }

        override fun onError(error: Int) {
            isListeningActive = false
            if (!confirmingWhatsApp || confirmDecisionMade) return
            val retryDelay = when (error) {
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> 400L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 450L
                else -> 350L
            }
            handler.removeCallbacks(confirmRetryListenRunnable)
            handler.postDelayed(confirmRetryListenRunnable, retryDelay)
        }

        override fun onResults(results: Bundle?) {
            isListeningActive = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            if (handleConfirmationCandidates(matches)) return
            if (confirmingWhatsApp && !confirmDecisionMade) {
                handler.removeCallbacks(confirmRetryListenRunnable)
                handler.postDelayed(confirmRetryListenRunnable, 300L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            handleConfirmationCandidates(matches)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun handleConfirmationCandidates(candidates: List<String>): Boolean {
        if (!confirmingWhatsApp || confirmDecisionMade || candidates.isEmpty()) return false

        // Always check CANCEL / NO words FIRST for safety!
        for (candidate in candidates) {
            val lower = candidate.lowercase().trim()
            if (CANCEL_WORDS.any { phraseMatches(lower, it) }) {
                finishWhatsAppConfirmation(
                    approved = false,
                    reason = "ठीक है सर, मैसेज कैंसल कर दिया।"
                )
                return true
            }
        }

        // Only trigger Send on clear, explicit confirmation words
        for (candidate in candidates) {
            val lower = candidate.lowercase().trim()
            if (CONFIRM_WORDS.any { phraseMatches(lower, it) }) {
                finishWhatsAppConfirmation(approved = true, reason = "")
                return true
            }
        }
        return false
    }

    private fun phraseMatches(text: String, phrase: String): Boolean {
        val isAscii = phrase.all { it.code < 128 }
        return if (isAscii) {
            Regex("\\b${Regex.escape(phrase)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
        } else {
            text.contains(phrase)
        }
    }

    private fun finishWhatsAppConfirmation(approved: Boolean, reason: String) {
        if (confirmDecisionMade) return
        confirmDecisionMade = true
        handler.removeCallbacks(confirmTimeoutRunnable)
        handler.removeCallbacks(confirmStartListenFallback)
        handler.removeCallbacks(confirmRetryListenRunnable)
        stopListeningInternal()

        if (approved) {
            showOrUpdateBubble(BUBBLE_AMBER)
            val accessibility = JarvisAccessibilityService.instance
            if (accessibility == null) {
                speakFeedbackAndResume("सर, एक्सेसिबिलिटी सर्विस चालू नहीं है, कृपया खुद Send दबा दें।")
                return
            }

            val clicked = accessibility.clickWhatsAppSendButton()
            if (clicked) {
                JarvisAudioFx.playCompleteChime(this)
                speakFeedbackAndResume("मैसेज भेज दिया सर।")
            } else {
                // Retry once after 450ms in case WhatsApp's UI node was still settling
                handler.postDelayed({
                    val retryClicked = JarvisAccessibilityService.instance?.clickWhatsAppSendButton() == true
                    if (retryClicked) {
                        JarvisAudioFx.playCompleteChime(this)
                        speakFeedbackAndResume("मैसेज भेज दिया सर।")
                    } else {
                        speakFeedbackAndResume("Send बटन नहीं मिला सर, कृपया खुद Send दबा दें।")
                    }
                }, 450L)
            }
        } else {
            speakFeedbackAndResume(reason.ifBlank { "मैसेज कैंसल कर दिया सर।" })
        }
    }

    private fun speakFeedbackAndResume(message: String) {
        confirmingWhatsApp = false
        confirmDecisionMade = false
        confirmRecipient = ""
        confirmMessage = ""

        if (serviceTtsReady && message.isNotBlank()) {
            configureServiceTts(message)
            serviceTts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_WA_DONE)
        }

        if (prefs.wakeWordEnabled) {
            updateNotification(getString(R.string.notif_text))
            showOrUpdateBubble(BUBBLE_CYAN)
            // Resume wake-word listening shortly after feedback begins
            scheduleWakeRestart(1800L)
        } else {
            removeFloatingBubble()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun cancelWhatsAppState() {
        confirmingWhatsApp = false
        confirmDecisionMade = false
        confirmRecipient = ""
        confirmMessage = ""
        handler.removeCallbacks(confirmTimeoutRunnable)
        handler.removeCallbacks(confirmStartListenFallback)
        handler.removeCallbacks(confirmRetryListenRunnable)
    }

    // ---- TextToSpeech inside Service ----

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            serviceTtsReady = true
            serviceTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == UTTERANCE_WA_PROMPT) {
                        handler.post { beginConfirmationListening() }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == UTTERANCE_WA_PROMPT) {
                        handler.post { beginConfirmationListening() }
                    }
                }
            })
            val pending = pendingSpeakAction
            pendingSpeakAction = null
            if (pending != null) {
                handler.post(pending)
            }
        } else {
            serviceTtsReady = false
        }
    }

    private fun configureServiceTts(forText: String) {
        val tts = serviceTts ?: return
        val preferHindi = JarvisVoicePicker.hasDevanagari(forText)
        val bestVoice = JarvisVoicePicker.pickBestVoice(tts, prefs.ttsVoiceName, preferHindi)
        if (bestVoice != null) {
            try {
                tts.voice = bestVoice
            } catch (_: Exception) {
            }
        } else {
            val locale = if (preferHindi) Locale("hi", "IN") else Locale("en", "GB")
            val res = tts.setLanguage(locale)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale("en", "IN"))
            }
        }
        tts.setPitch(prefs.ttsPitch)
        tts.setSpeechRate(prefs.ttsSpeed)
    }

    // ---- Floating Movable Bubble Overlay (SYSTEM_ALERT_WINDOW) ----

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun showOrUpdateBubble(colorHex: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            removeFloatingBubble()
            return
        }
        val wm = windowManager ?: return

        if (bubbleView == null) {
            val view = LayoutInflater.from(this).inflate(R.layout.view_floating_bubble, null)
            val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 24
                y = (resources.displayMetrics.heightPixels * 0.30f).toInt()
            }

            view.setOnTouchListener(object : View.OnTouchListener {
                private var startX = 0
                private var startY = 0
                private var touchX = 0f
                private var touchY = 0f
                private var moved = false

                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            startX = params.x
                            startY = params.y
                            touchX = event.rawX
                            touchY = event.rawY
                            moved = false
                            return true
                        }

                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - touchX).toInt()
                            val dy = (event.rawY - touchY).toInt()
                            if (abs(dx) > 10 || abs(dy) > 10) moved = true
                            params.x = startX + dx
                            params.y = startY + dy
                            try {
                                wm.updateViewLayout(view, params)
                            } catch (_: Exception) {
                            }
                            return true
                        }

                        MotionEvent.ACTION_UP -> {
                            if (!moved) {
                                // Tapping the floating bubble brings JARVIS HUD straight to front
                                launchJarvisHud("")
                            }
                            return true
                        }
                    }
                    return false
                }
            })

            try {
                wm.addView(view, params)
                bubbleView = view
                bubbleParams = params
            } catch (_: Exception) {
                return
            }
        }

        bubbleView?.let { v ->
            val tint = ColorStateList.valueOf(colorHex)
            v.findViewById<ImageView>(R.id.ivBubbleCore)?.imageTintList = tint
            v.findViewById<View>(R.id.bubbleDot)?.backgroundTintList = tint
        }
    }

    private fun removeFloatingBubble() {
        val view = bubbleView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
        }
        bubbleView = null
        bubbleParams = null
    }

    // ---- Foreground Notification ----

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
            .setColor(BUBBLE_CYAN)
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

    // ---- Background Wake-Word SpeechRecognizer Loop ----

    private fun scheduleWakeRestart(delayMs: Long) {
        if (isDestroyedFlag || isPausedForHud || confirmingWhatsApp) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs)
    }

    private fun startWakeListeningCycle() {
        if (isDestroyedFlag || isPausedForHud || confirmingWhatsApp || isListeningActive) return

        if (!hasMicPermission()) {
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
            destroyRecognizer()
            scheduleWakeRestart(1200L)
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
            // Always destroy & recreate cleanly on ERROR_SERVER_DISCONNECTED (11) or busy
            if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
            ) {
                destroyRecognizer()
            }
            val backoff = when (error) {
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> 400L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 900L
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 5000L
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> 2000L
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 250L
                else -> 750L
            }
            scheduleWakeRestart(backoff)
        }

        override fun onResults(results: Bundle?) {
            isListeningActive = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val triggered = checkForWakeWord(matches, isFinal = true)
            if (!triggered) {
                scheduleWakeRestart(250L)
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
            removeFloatingBubble()
            JarvisAudioFx.playWakeChime(this)
            launchJarvisHud(trailingCommand)
            return true
        }
        return false
    }

    private fun findWakeWordMatch(text: String): String? {
        val lower = text.lowercase().trim()
        if (lower.isEmpty()) return null
        WAKE_WORDS.firstOrNull { lower.contains(it) }?.let { return it }
        val collapsed = lower.replace(Regex("[\\s.,!?।\\-]+"), "")
        if (COLLAPSED_WAKE_WORDS.any { collapsed.contains(it) }) {
            return lower
        }
        return null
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
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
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
        cancelWhatsAppState()
        handler.removeCallbacksAndMessages(null)
        removeFloatingBubble()
        stopListeningInternal()
        serviceTts?.stop()
        serviceTts?.shutdown()
        serviceTts = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.jarvis.assistant.action.START_WAKE"
        const val ACTION_STOP = "com.jarvis.assistant.action.STOP_WAKE"
        const val ACTION_PAUSE = "com.jarvis.assistant.action.PAUSE_WAKE"
        const val ACTION_RESUME = "com.jarvis.assistant.action.RESUME_WAKE"
        const val ACTION_CONFIRM_WHATSAPP = "com.jarvis.assistant.action.CONFIRM_WHATSAPP"

        const val EXTRA_WA_RECIPIENT = "extra_wa_recipient"
        const val EXTRA_WA_MESSAGE = "extra_wa_message"

        private const val UTTERANCE_WA_PROMPT = "jarvis_wa_confirm_prompt"
        private const val UTTERANCE_WA_DONE = "jarvis_wa_confirm_done"
        private const val CONFIRM_TIMEOUT_MS = 8_000L

        private const val NOTIF_ID_FOREGROUND = 1001
        private const val NOTIF_ID_TRIGGER = 1002

        private const val BUBBLE_CYAN = 0xFF00E5FF.toInt()
        private const val BUBBLE_GREEN = 0xFF00FF9C.toInt()
        private const val BUBBLE_AMBER = 0xFFFFB300.toInt()

        private val CANCEL_WORDS = listOf(
            "cancel", "don't send", "do not send", "no", "nope", "stop", "wait", "never",
            "ना", "नहीं", "नही", "मत", "रद्द", "कैंसल", "रुको", "रुक", "मत भेजो", "नहीं भेजना"
        )

        private val CONFIRM_WORDS = listOf(
            "ok send", "send it", "yes", "yeah", "yep", "send", "confirm", "go ahead",
            "हाँ", "हां", "हा ", "जी हाँ", "जी हां", "भेज दो", "भेजो", "भेज दे", "सेंड", "ओके सेंड", "कर दो"
        )

        private val WAKE_WORDS = listOf(
            "jarvis", "jarvish", "jarves", "jarvas", "jarviss", "jarvies", "jarviz",
            "jervis", "jervish", "harvis", "charvis", "sarvis", "garvis", "jaavis", "jabis",
            "jar vis", "jar viz", "jar vish",
            "जार्विस", "जर्विस", "जारवीस", "जारविस", "जरविस", "जार्बिस", "जाविस",
            "जारविश", "जर्विश", "जार्वेस", "जर्वेस", "जार्वस", "जॉर्विस", "जॉरविस",
            "जारबीस", "जार विस", "जर विस"
        )

        private val COLLAPSED_WAKE_WORDS = listOf(
            "jarvis", "jarvish", "jarves", "jarviz", "jervis", "harvis",
            "जार्विस", "जर्विस", "जारविस", "जारवीस", "जार्बिस"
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

        /**
         * Ensures the foreground service runs over WhatsApp to speak the mandatory
         * confirmation prompt, listen for yes/no (8s timeout), and click Send ONLY if confirmed.
         */
        fun startWhatsAppConfirmation(context: Context, recipientName: String, messageText: String) {
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_CONFIRM_WHATSAPP
                putExtra(EXTRA_WA_RECIPIENT, recipientName)
                putExtra(EXTRA_WA_MESSAGE, messageText)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
