package com.jarvis.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.jarvis.assistant.actions.ActionExecutor
import com.jarvis.assistant.brain.GeminiClient
import com.jarvis.assistant.data.HudState
import com.jarvis.assistant.data.JarvisPrefs
import com.jarvis.assistant.databinding.ActivityMainBinding
import com.jarvis.assistant.databinding.DialogNotesBinding
import com.jarvis.assistant.databinding.DialogSettingsBinding
import com.jarvis.assistant.service.WakeWordService
import com.jarvis.assistant.ui.NotesAdapter
import com.jarvis.assistant.voice.ElevenLabsClient
import com.jarvis.assistant.voice.JarvisAudioFx
import com.jarvis.assistant.voice.JarvisVoicePicker
import android.widget.SeekBar
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: JarvisPrefs
    private lateinit var actionExecutor: ActionExecutor
    private lateinit var elevenLabsClient: ElevenLabsClient
    private val geminiClient = GeminiClient()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var ttsReady = false
    private var isListening = false
    private var currentHudState = HudState.IDLE
    private var pendingStartListeningAfterPerm = false
    private var pendingWakeStartAfterPerm = false
    private var shouldAutoListenOnResume = false
    private var isModalDialogOpen = false
    private var skipNextWakeChime = false
    private var serverDisconnectRetries = 0
    private var activeWhatsAppHandoff = false

    private val autoListenRunnable = Runnable {
        if (isFinishing || isDestroyed || isModalDialogOpen) return@Runnable
        if (!hasRecordAudioPermission() || prefs.apiKey.isBlank()) return@Runnable
        if (isListening || currentHudState == HudState.THINKING || currentHudState == HudState.SPEAKING) {
            return@Runnable
        }
        val playChime = !skipNextWakeChime
        skipNextWakeChime = false
        startVoiceListening(playChime = playChime)
    }

    private val serverDisconnectRetryRunnable = Runnable {
        if (isFinishing || isDestroyed || isModalDialogOpen || !hasWindowFocus()) return@Runnable
        if (hasRecordAudioPermission() && !isListening) {
            startVoiceListening(playChime = false)
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasRecordAudioPermission()
        if (micGranted) {
            if (pendingWakeStartAfterPerm) {
                pendingWakeStartAfterPerm = false
                enableWakeWordService(true)
            }
            if (pendingStartListeningAfterPerm) {
                pendingStartListeningAfterPerm = false
                startVoiceListening()
            }
        } else {
            pendingStartListeningAfterPerm = false
            pendingWakeStartAfterPerm = false
            updateHudState(HudState.ERROR, "PERM_DENIED")
            setSubtitle("Microphone permission zaroori hai. App settings se allow karein.", null)
        }
        updateChips()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableWakeOverLockScreen()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configureImmersiveHud()

        prefs = JarvisPrefs(this)
        actionExecutor = ActionExecutor(this, prefs)
        elevenLabsClient = ElevenLabsClient(this)
        textToSpeech = TextToSpeech(this, this)

        setupClicks()
        updateNotesBadge()
        updateChips()
        updateSystemLine()

        // Ensure background wake-word service matches saved preference
        if (prefs.wakeWordEnabled && hasRecordAudioPermission() && !WakeWordService.isRunning) {
            WakeWordService.start(this)
        }

        // Auto-listen on initial app launch when enabled
        shouldAutoListenOnResume = prefs.autoListenOnOpen
        handleIncomingIntent(intent)
    }

    override fun onRestart() {
        super.onRestart()
        // Coming back to foreground from launcher/home/another app
        if (prefs.autoListenOnOpen) {
            shouldAutoListenOnResume = true
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        activeWhatsAppHandoff = false
        serverDisconnectRetries = 0
        // Pause background wake-word recognizer while HUD is foregrounded to avoid mic contention
        if (WakeWordService.isRunning) {
            WakeWordService.pause(this)
        }
        updateNotesBadge()
        updateChips()
        updateSystemLine()

        if (shouldAutoListenOnResume) {
            shouldAutoListenOnResume = false
            if (prefs.autoListenOnOpen && !isModalDialogOpen &&
                hasRecordAudioPermission() && prefs.apiKey.isNotBlank() &&
                currentHudState != HudState.THINKING && currentHudState != HudState.SPEAKING
            ) {
                scheduleAutoListen(AUTO_LISTEN_DELAY_MS)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(autoListenRunnable)
        mainHandler.removeCallbacks(serverDisconnectRetryRunnable)
        stopVoiceListening(silent = true)
        destroySpeechRecognizer()
        elevenLabsClient.stop()
        if (!activeWhatsAppHandoff && prefs.wakeWordEnabled && hasRecordAudioPermission()) {
            if (WakeWordService.isRunning) {
                WakeWordService.resume(this)
            } else {
                WakeWordService.start(this)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        destroySpeechRecognizer()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        destroySpeechRecognizer()
        elevenLabsClient.stop()
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
        super.onDestroy()
    }

    private fun enableWakeOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun configureImmersiveHud() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val topPadBase = dp(14)
        val botPadBase = dp(18)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                dp(16),
                bars.top + topPadBase,
                dp(16),
                dp(10)
            )
            binding.bottomContainer.setPadding(
                dp(16),
                0,
                dp(16),
                bars.bottom + botPadBase
            )
            insets
        }
    }

    private fun setupClicks() {
        binding.jarvisHudView.onCoreClickListener = {
            binding.jarvisHudView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onCoreTapped()
        }

        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.btnNotes.setOnClickListener { showNotesDialog() }

        binding.chipWakeWord.setOnClickListener {
            val next = !prefs.wakeWordEnabled
            if (next && !hasRecordAudioPermission()) {
                pendingWakeStartAfterPerm = true
                requestCorePermissions()
            } else {
                enableWakeWordService(next)
            }
        }

        binding.chipLanguage.setOnClickListener {
            prefs.languageTag = if (prefs.languageTag == JarvisPrefs.LANG_HI_IN) {
                JarvisPrefs.LANG_EN_IN
            } else {
                JarvisPrefs.LANG_HI_IN
            }
            configureTtsLanguage()
            updateChips()
            val label = if (prefs.languageTag == JarvisPrefs.LANG_HI_IN) "Hindi (hi-IN)" else "English (en-IN)"
            setSubtitle("Language switched to $label.", null)
        }

        binding.chipBattery.setOnClickListener {
            promptBatteryOptimizationExemption()
        }
    }

    private fun scheduleAutoListen(delayMs: Long) {
        mainHandler.removeCallbacks(autoListenRunnable)
        mainHandler.postDelayed(autoListenRunnable, delayMs)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val wakeTriggered = intent.getBooleanExtra(EXTRA_WAKE_TRIGGERED, false)
        val initialCommand = intent.getStringExtra(EXTRA_INITIAL_COMMAND)?.trim().orEmpty()
        if (!wakeTriggered && initialCommand.isEmpty()) return

        // Clear flags so config changes don't re-fire
        intent.removeExtra(EXTRA_WAKE_TRIGGERED)
        intent.removeExtra(EXTRA_INITIAL_COMMAND)

        binding.jarvisHudView.triggerRipple()
        if (initialCommand.isNotEmpty()) {
            // Skip auto-listen because we already have the spoken command
            shouldAutoListenOnResume = false
            mainHandler.removeCallbacks(autoListenRunnable)
            processUserCommand(initialCommand)
        } else {
            // Wake word ALWAYS listens right away after 300ms (service already played wake chime)
            shouldAutoListenOnResume = false
            skipNextWakeChime = true
            if (hasRecordAudioPermission()) {
                scheduleAutoListen(AUTO_LISTEN_DELAY_MS)
            } else {
                pendingStartListeningAfterPerm = true
                requestCorePermissions()
            }
        }
    }

    private fun onCoreTapped() {
        mainHandler.removeCallbacks(autoListenRunnable)
        when (currentHudState) {
            HudState.IDLE, HudState.ERROR -> {
                if (!hasRecordAudioPermission()) {
                    pendingStartListeningAfterPerm = true
                    requestCorePermissions()
                    return
                }
                if (prefs.apiKey.isBlank()) {
                    updateHudState(HudState.ERROR, "NO_API_KEY")
                    setSubtitle("Pehle Settings mein apni Gemini API key save karein, sir.", null)
                    showSettingsDialog()
                    return
                }
                startVoiceListening()
            }

            HudState.LISTENING -> stopVoiceListening(silent = false)

            HudState.SPEAKING -> {
                elevenLabsClient.stop()
                textToSpeech?.stop()
                updateHudState(HudState.IDLE, "READY")
            }

            HudState.THINKING -> {
                // Ignore double taps while Gemini is responding
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestCorePermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        audioPermissionLauncher.launch(perms.toTypedArray())
    }

    private fun startVoiceListening(playChime: Boolean = true) {
        if (isListening) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateHudState(HudState.ERROR, "NO_STT")
            setSubtitle("Is device par SpeechRecognizer उपलब्ध नहीं है।", null)
            return
        }

        // Release mic from wake-word service if running
        if (WakeWordService.isRunning) {
            WakeWordService.pause(this)
        }
        elevenLabsClient.stop()
        textToSpeech?.stop()
        if (playChime) {
            JarvisAudioFx.playWakeChime(this)
        }

        try {
            destroySpeechRecognizer()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(hudRecognitionListener)
            }

            val lang = prefs.languageTag
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }

            isListening = true
            updateHudState(HudState.LISTENING, lang.uppercase())
            setSubtitle(
                if (lang == JarvisPrefs.LANG_HI_IN) "सुन रहा हूँ सर…" else "Listening, sir…",
                ""
            )
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            isListening = false
            updateHudState(HudState.ERROR, "MIC_ERROR")
            setSubtitle("Mic start nahi ho saka: ${e.message}", null)
        }
    }

    private fun stopVoiceListening(silent: Boolean) {
        if (!isListening) return
        isListening = false
        try {
            if (silent) {
                speechRecognizer?.cancel()
            } else {
                speechRecognizer?.stopListening()
            }
        } catch (_: Exception) {
        }
        binding.jarvisHudView.setAudioLevel(0f)
        if (silent && currentHudState == HudState.LISTENING) {
            updateHudState(HudState.IDLE, "IDLE")
        }
    }

    private fun destroySpeechRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        isListening = false
    }

    private val hudRecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            serverDisconnectRetries = 0
            updateHudState(HudState.LISTENING, prefs.languageTag.uppercase())
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            binding.jarvisHudView.setAudioLevel(normalized)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            isListening = false
            binding.jarvisHudView.setAudioLevel(0f)
        }

        override fun onError(error: Int) {
            isListening = false
            binding.jarvisHudView.setAudioLevel(0f)

            // Fix STT_ERR_11 (ERROR_SERVER_DISCONNECTED): destroy cleanly and recreate after 400ms
            if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
                destroySpeechRecognizer()
                if (serverDisconnectRetries < 2 && !isFinishing && !isDestroyed && !isModalDialogOpen) {
                    serverDisconnectRetries++
                    updateHudState(HudState.THINKING, "RECONNECTING")
                    setSubtitle("Speech service reconnect ho rahi hai…", null)
                    mainHandler.removeCallbacks(serverDisconnectRetryRunnable)
                    mainHandler.postDelayed(serverDisconnectRetryRunnable, 400L)
                    return
                }
            } else if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                destroySpeechRecognizer()
            }

            val message = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> "आवाज़ समझ नहीं आई सर। दोबारा कोशिश करें।"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "कुछ सुनाई नहीं दिया। कोर पर टैप करके फिर बोलें।"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "नेटवर्क एरर। इंटरनेट कनेक्शन जांचें।"
                SpeechRecognizer.ERROR_AUDIO -> "ऑडियो रिकॉर्डिंग एरर।"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "SpeechRecognizer व्यस्त है। एक सेकंड बाद टैप करें।"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission आवश्यक है।"
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Speech service disconnect हो गई। दोबारा टैप करें।"
                else -> "Speech error ($error)"
            }
            updateHudState(HudState.ERROR, "STT_ERR_$error")
            setSubtitle(message, null)
            scheduleReturnToIdle(3200L)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            serverDisconnectRetries = 0
            binding.jarvisHudView.setAudioLevel(0f)
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val spokenText = matches.firstOrNull()?.trim().orEmpty()
            if (spokenText.isEmpty()) {
                updateHudState(HudState.IDLE, "IDLE")
                return
            }
            processUserCommand(spokenText)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (partial.isNotEmpty()) {
                binding.tvUserTranscript.visibility = View.VISIBLE
                binding.tvUserTranscript.text = "YOU: $partial"
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun processUserCommand(userText: String) {
        val configuredModel = prefs.modelName
        updateHudState(HudState.THINKING, configuredModel.uppercase())
        setSubtitle("सोच रहा हूँ सर…", "YOU: $userText")

        lifecycleScope.launch {
            val result = geminiClient.askJarvis(
                apiKey = prefs.apiKey,
                modelName = configuredModel,
                userText = userText,
                savedNotesSummary = prefs.formatNotesForPrompt(),
                languageTag = prefs.languageTag,
                cachedModels = prefs.getCachedModels()
            )

            result.onSuccess { callResult ->
                if (callResult.discoveredModels.isNotEmpty()) {
                    prefs.saveCachedModels(callResult.discoveredModels)
                }
                // Always lock & remember the verified working model (never revert to overloaded higher models)
                prefs.lastVerifiedModel = callResult.usedModel
                if (callResult.autoSwitchedFrom != null) {
                    prefs.modelName = callResult.usedModel
                    updateSystemLine()
                    Toast.makeText(
                        this@MainActivity,
                        "Locked working model: ${callResult.usedModel} (from ${callResult.autoSwitchedFrom})",
                        Toast.LENGTH_LONG
                    ).show()
                }
                val actionOutcome = actionExecutor.execute(callResult.response)
                if (actionOutcome.notesChanged) {
                    updateNotesBadge()
                }
                setSubtitle(actionOutcome.displayText, "YOU: $userText")
                binding.tvActionTag.text = actionOutcome.statusBadge

                // Release Activity microphone immediately when launching another app
                if (actionOutcome.handsOffToExternalApp) {
                    mainHandler.removeCallbacks(autoListenRunnable)
                    mainHandler.removeCallbacks(serverDisconnectRetryRunnable)
                    destroySpeechRecognizer()

                    val waPending = actionOutcome.pendingWhatsApp
                    if (waPending != null) {
                        activeWhatsAppHandoff = true
                        WakeWordService.startWhatsAppConfirmation(
                            this@MainActivity,
                            waPending.recipientName,
                            waPending.messageText
                        )
                    } else if (prefs.wakeWordEnabled && hasRecordAudioPermission()) {
                        if (WakeWordService.isRunning) {
                            WakeWordService.resume(this@MainActivity)
                        } else {
                            WakeWordService.start(this@MainActivity)
                        }
                    }
                }

                if (!actionOutcome.suppressLocalSpeech && actionOutcome.speechText.isNotBlank()) {
                    JarvisAudioFx.playCompleteChime(this@MainActivity)
                    speakText(actionOutcome.speechText)
                } else {
                    updateHudState(HudState.IDLE, actionOutcome.statusBadge)
                }
            }.onFailure { err ->
                val msg = err.message ?: "Unknown error"
                updateHudState(HudState.ERROR, "API_ERROR")
                setSubtitle(msg, "YOU: $userText")
                scheduleReturnToIdle(4500L)
            }
        }
    }

    // ---- JARVIS Voice (ElevenLabs optional + built-in deep male TTS fallback) ----

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            configureTtsLanguage()
            textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    runOnUiThread { updateHudState(HudState.SPEAKING, binding.tvActionTag.text.toString()) }
                }

                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        if (currentHudState == HudState.SPEAKING) {
                            updateHudState(HudState.IDLE, "READY")
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        if (currentHudState == HudState.SPEAKING) {
                            updateHudState(HudState.IDLE, "IDLE")
                        }
                    }
                }
            })
        } else {
            ttsReady = false
        }
    }

    private fun configureTtsLanguage(
        forText: String = "",
        overrideVoiceName: String = prefs.ttsVoiceName,
        overridePitch: Float = prefs.ttsPitch,
        overrideSpeed: Float = prefs.ttsSpeed
    ) {
        val tts = textToSpeech ?: return
        if (!ttsReady) return

        val preferHindi = if (forText.isNotBlank()) {
            JarvisVoicePicker.hasDevanagari(forText)
        } else {
            prefs.languageTag == JarvisPrefs.LANG_HI_IN
        }

        val bestVoice = JarvisVoicePicker.pickBestVoice(tts, overrideVoiceName, preferHindi)
        if (bestVoice != null) {
            try {
                tts.voice = bestVoice
            } catch (_: Exception) {
                // Fall back to Locale selection below
            }
        } else {
            val preferred = if (preferHindi) Locale("hi", "IN") else Locale("en", "GB")
            val res = tts.setLanguage(preferred)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                val fallback = if (preferHindi) Locale("en", "IN") else Locale("en", "US")
                tts.setLanguage(fallback)
            }
        }

        tts.setPitch(overridePitch.coerceIn(0.60f, 1.30f))
        tts.setSpeechRate(overrideSpeed.coerceIn(0.70f, 1.40f))
    }

    private fun speakText(
        text: String,
        overrideVoiceName: String = prefs.ttsVoiceName,
        overridePitch: Float = prefs.ttsPitch,
        overrideSpeed: Float = prefs.ttsSpeed,
        overrideElevenKey: String = prefs.elevenLabsApiKey,
        overrideElevenVoiceId: String = prefs.elevenLabsVoiceId,
        onStatus: ((String) -> Unit)? = null
    ) {
        if (text.isBlank()) {
            updateHudState(HudState.IDLE, binding.tvActionTag.text.toString())
            return
        }

        elevenLabsClient.stop()
        textToSpeech?.stop()

        val elevenKey = overrideElevenKey.trim()
        if (elevenKey.isNotBlank()) {
            val voiceId = overrideElevenVoiceId.trim().ifBlank { ElevenLabsClient.DEFAULT_VOICE_ID }
            onStatus?.invoke("Synthesizing via ElevenLabs (eleven_flash_v2_5)…")
            updateHudState(HudState.SPEAKING, binding.tvActionTag.text.toString())
            lifecycleScope.launch {
                val synth = elevenLabsClient.synthesizeToCache(
                    apiKey = elevenKey,
                    voiceId = voiceId,
                    text = text,
                    speed = overrideSpeed
                )
                synth.onSuccess { audioFile ->
                    onStatus?.invoke("Playing ElevenLabs voice ($voiceId)")
                    elevenLabsClient.playAudioFile(
                        audioFile = audioFile,
                        onStart = {
                            runOnUiThread {
                                updateHudState(HudState.SPEAKING, binding.tvActionTag.text.toString())
                            }
                        },
                        onComplete = {
                            runOnUiThread {
                                if (currentHudState == HudState.SPEAKING) {
                                    updateHudState(HudState.IDLE, "READY")
                                }
                            }
                        },
                        onError = {
                            runOnUiThread {
                                onStatus?.invoke("ElevenLabs playback failed — using built-in Jarvis TTS")
                                speakWithAndroidTts(text, overrideVoiceName, overridePitch, overrideSpeed)
                            }
                        }
                    )
                }.onFailure { err ->
                    onStatus?.invoke("ElevenLabs fallback (${err.message?.take(48)}) → built-in TTS")
                    speakWithAndroidTts(text, overrideVoiceName, overridePitch, overrideSpeed)
                }
            }
            return
        }

        speakWithAndroidTts(text, overrideVoiceName, overridePitch, overrideSpeed)
    }

    private fun speakWithAndroidTts(
        text: String,
        overrideVoiceName: String,
        overridePitch: Float,
        overrideSpeed: Float
    ) {
        if (!ttsReady) {
            updateHudState(HudState.IDLE, binding.tvActionTag.text.toString())
            return
        }
        configureTtsLanguage(
            forText = text,
            overrideVoiceName = overrideVoiceName,
            overridePitch = overridePitch,
            overrideSpeed = overrideSpeed
        )
        updateHudState(HudState.SPEAKING, binding.tvActionTag.text.toString())
        val utteranceId = "jarvis_${System.currentTimeMillis()}"
        textToSpeech?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    // ---- UI State helpers ----

    private fun updateHudState(state: HudState, tag: String) {
        currentHudState = state
        binding.jarvisHudView.setState(state)
        binding.tvActionTag.text = tag

        val accentColor = when (state) {
            HudState.IDLE -> R.color.hud_cyan
            HudState.LISTENING -> R.color.hud_green
            HudState.THINKING -> R.color.hud_amber
            HudState.SPEAKING -> R.color.hud_blue
            HudState.ERROR -> R.color.hud_red
        }
        val resolved = ContextCompat.getColor(this, accentColor)
        binding.statusLed.backgroundTintList = ColorStateList.valueOf(resolved)
        binding.tvActionTag.setTextColor(resolved)
    }

    private fun setSubtitle(jarvisText: String, userText: String?) {
        binding.tvJarvisSubtitle.text = jarvisText
        if (userText != null) {
            if (userText.isBlank()) {
                binding.tvUserTranscript.visibility = View.GONE
            } else {
                binding.tvUserTranscript.visibility = View.VISIBLE
                binding.tvUserTranscript.text = userText
            }
        }
    }

    private fun scheduleReturnToIdle(delayMs: Long) {
        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed && currentHudState == HudState.ERROR) {
                updateHudState(HudState.IDLE, "READY")
            }
        }, delayMs)
    }

    private fun updateNotesBadge() {
        val count = prefs.getNotes().size
        binding.tvNotesBadge.text = if (count > 0) "NOTES ($count)" else getString(R.string.btn_notes)
    }

    private fun updateSystemLine() {
        binding.tvSystemLine.text = "MK-VII  •  ${prefs.modelName.uppercase()}"
    }

    private fun updateChips() {
        val wakeOn = prefs.wakeWordEnabled
        binding.chipWakeWord.text = if (wakeOn) getString(R.string.wake_word_on) else getString(R.string.wake_word_off)
        binding.chipWakeWord.setTextColor(
            ContextCompat.getColor(this, if (wakeOn) R.color.hud_green else R.color.hud_text_secondary)
        )

        binding.chipLanguage.text =
            if (prefs.languageTag == JarvisPrefs.LANG_HI_IN) getString(R.string.lang_hi) else getString(R.string.lang_en)

        val exempted = isBatteryOptimizationIgnored()
        binding.chipBattery.text = if (exempted) "BAT: OK" else getString(R.string.battery_opt)
        binding.chipBattery.setTextColor(
            ContextCompat.getColor(this, if (exempted) R.color.hud_cyan else R.color.hud_amber)
        )
    }

    private fun enableWakeWordService(enabled: Boolean) {
        prefs.wakeWordEnabled = enabled
        if (enabled) {
            if (!hasRecordAudioPermission()) {
                pendingWakeStartAfterPerm = true
                requestCorePermissions()
                return
            }
            WakeWordService.start(this)
            // Keep paused right now since MainActivity is visible; it resumes automatically in onPause()
            mainHandler.postDelayed({
                if (!isFinishing && hasWindowFocus()) WakeWordService.pause(this)
            }, 350L)
            Toast.makeText(
                this,
                "Wake-word service enabled (active in background)",
                Toast.LENGTH_SHORT
            ).show()
            if (!isBatteryOptimizationIgnored()) {
                promptBatteryOptimizationExemption()
            }
        } else {
            WakeWordService.stop(this)
            Toast.makeText(this, "Wake-word service stopped", Toast.LENGTH_SHORT).show()
        }
        updateChips()
    }

    private fun isBatteryOptimizationIgnored(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun promptBatteryOptimizationExemption() {
        if (isBatteryOptimizationIgnored()) {
            Toast.makeText(this, "Battery optimization already exempted", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Unable to open battery settings", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---- Dialogs ----

    private fun showSettingsDialog() {
        mainHandler.removeCallbacks(autoListenRunnable)
        isModalDialogOpen = true

        val dialog = Dialog(this, R.style.Theme_JarvisHud_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val db = DialogSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(db.root)
        dialog.setOnDismissListener { isModalDialogOpen = false }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val currentKey = prefs.apiKey
        db.etApiKey.setText(currentKey)
        db.tvKeyStatus.text = if (currentKey.isNotBlank()) {
            "Saved key: ${currentKey.take(6)}•••• (${currentKey.length} chars) — Encrypted"
        } else {
            "No key saved yet. Enter your Google AI Studio key."
        }

        var keyVisible = false
        db.btnToggleKeyVisibility.setOnClickListener {
            keyVisible = !keyVisible
            db.etApiKey.transformationMethod = if (keyVisible) {
                HideReturnsTransformationMethod.getInstance()
            } else {
                PasswordTransformationMethod.getInstance()
            }
            db.etApiKey.setSelection(db.etApiKey.text.length)
            db.btnToggleKeyVisibility.text = if (keyVisible) "HIDE" else "SHOW"
        }

        // Sticky active model & manual selectable list via AUTO button
        val verifiedModel = prefs.lastVerifiedModel
        db.etModelName.setText(prefs.modelName)
        db.tvModelStatus.text = if (verifiedModel.isNotBlank() && verifiedModel.equals(prefs.modelName, ignoreCase = true)) {
            "Locked working model: $verifiedModel (failover on 503/429/404)"
        } else {
            "Active: ${prefs.modelName} (sticky; failover only on 503/429/404)"
        }

        db.btnAutoModel.setOnClickListener {
            val candidateKey = db.etApiKey.text.toString().trim().ifBlank { prefs.apiKey }
            if (candidateKey.isBlank()) {
                db.tvModelStatus.text = "Enter an API key first to list available models."
                return@setOnClickListener
            }
            db.btnAutoModel.isEnabled = false
            db.btnAutoModel.text = "…"
            db.tvModelStatus.text = "Fetching available generateContent models…"
            db.tvModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.hud_text_secondary))
            lifecycleScope.launch {
                val found = geminiClient.discoverAvailableModels(candidateKey)
                if (!dialog.isShowing) return@launch
                db.btnAutoModel.isEnabled = true
                db.btnAutoModel.text = "AUTO"
                found.onSuccess { models ->
                    if (models.isEmpty()) {
                        db.tvModelStatus.text = "No compatible Gemini generateContent models found."
                        db.tvModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.hud_red))
                        return@onSuccess
                    }
                    prefs.saveCachedModels(models)
                    showModelPickerDialog(models, db.etModelName.text.toString()) { selected ->
                        // Fill the input field only; user locks it by tapping SAVE (never auto-overwrites manual choice)
                        db.etModelName.setText(selected)
                        db.tvModelStatus.text = "Selected: $selected (tap SAVE to lock)"
                        db.tvModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.hud_green))
                    }
                }.onFailure { err ->
                    db.tvModelStatus.text = "Model list failed: ${err.message}"
                    db.tvModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.hud_red))
                }
            }
        }

        if (prefs.languageTag == JarvisPrefs.LANG_HI_IN) {
            db.rbHindi.isChecked = true
        } else {
            db.rbEnglish.isChecked = true
        }

        db.switchAutoListen.isChecked = prefs.autoListenOnOpen
        db.switchWakeWord.isChecked = prefs.wakeWordEnabled
        db.switchSfx.isChecked = prefs.soundEffectsEnabled

        // ---- JARVIS VOICE Controls ----
        var selectedVoiceName = prefs.ttsVoiceName
        var previewPitch = prefs.ttsPitch
        var previewSpeed = prefs.ttsSpeed

        fun updateVoiceButtonLabel() {
            db.btnSelectVoice.text = if (selectedVoiceName.isBlank()) {
                "Auto (Best Deep Male)"
            } else {
                selectedVoiceName
            }
        }

        fun syncVoiceSliders() {
            db.seekPitch.progress = (((previewPitch - 0.60f) * 100f).toInt()).coerceIn(0, 70)
            db.tvPitchValue.text = String.format(Locale.US, "%.2fx", previewPitch)
            db.seekSpeed.progress = (((previewSpeed - 0.70f) * 100f).toInt()).coerceIn(0, 70)
            db.tvSpeedValue.text = String.format(Locale.US, "%.2fx", previewSpeed)
        }

        updateVoiceButtonLabel()
        syncVoiceSliders()

        db.seekPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                previewPitch = 0.60f + (progress / 100f)
                db.tvPitchValue.text = String.format(Locale.US, "%.2fx", previewPitch)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        db.seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                previewSpeed = 0.70f + (progress / 100f)
                db.tvSpeedValue.text = String.format(Locale.US, "%.2fx", previewSpeed)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        db.btnSelectVoice.setOnClickListener {
            val tts = textToSpeech
            if (tts == null || !ttsReady) {
                Toast.makeText(this, "TTS engine still initializing…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showVoicePickerDialog(tts, selectedVoiceName) { chosenName ->
                selectedVoiceName = chosenName
                updateVoiceButtonLabel()
                db.tvVoiceStatus.text = if (chosenName.isBlank()) {
                    "Auto deep male voice (en-GB male / hi-in-x-hid)"
                } else {
                    "Selected TTS voice: $chosenName (tap SAVE)"
                }
                db.tvVoiceStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.hud_cyan))
            }
        }

        db.btnJarvisPreset.setOnClickListener {
            selectedVoiceName = ""
            previewPitch = JarvisPrefs.DEFAULT_TTS_PITCH
            previewSpeed = JarvisPrefs.DEFAULT_TTS_SPEED
            updateVoiceButtonLabel()
            syncVoiceSliders()
            db.tvVoiceStatus.text = "Jarvis Preset applied: 0.88x pitch • 1.02x speed • Auto deep male"
            db.tvVoiceStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.hud_cyan))
        }

        db.etElevenKey.setText(prefs.elevenLabsApiKey)
        db.etElevenVoiceId.setText(prefs.elevenLabsVoiceId)

        var elevenKeyVisible = false
        db.btnToggleElevenKey.setOnClickListener {
            elevenKeyVisible = !elevenKeyVisible
            db.etElevenKey.transformationMethod = if (elevenKeyVisible) {
                HideReturnsTransformationMethod.getInstance()
            } else {
                PasswordTransformationMethod.getInstance()
            }
            db.etElevenKey.setSelection(db.etElevenKey.text.length)
            db.btnToggleElevenKey.text = if (elevenKeyVisible) "HIDE" else "SHOW"
        }

        db.btnTestVoice.setOnClickListener {
            val testLine = "At your service, sir. All systems are online."
            val elKey = db.etElevenKey.text.toString().trim()
            val elVoice = db.etElevenVoiceId.text.toString().trim()
                .ifBlank { ElevenLabsClient.DEFAULT_VOICE_ID }
            if (db.switchSfx.isChecked) {
                JarvisAudioFx.playCompleteChime(this@MainActivity)
            }
            db.tvVoiceStatus.text = if (elKey.isNotBlank()) {
                "Previewing ElevenLabs ($elVoice)…"
            } else {
                "Previewing built-in Jarvis TTS…"
            }
            db.tvVoiceStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.hud_green))
            speakText(
                text = testLine,
                overrideVoiceName = selectedVoiceName,
                overridePitch = previewPitch,
                overrideSpeed = previewSpeed,
                overrideElevenKey = elKey,
                overrideElevenVoiceId = elVoice,
                onStatus = { status ->
                    runOnUiThread {
                        if (dialog.isShowing) {
                            db.tvVoiceStatus.text = status
                        }
                    }
                }
            )
        }

        val exempted = isBatteryOptimizationIgnored()
        db.btnBatteryOpt.text = if (exempted) {
            getString(R.string.settings_battery_ok)
        } else {
            getString(R.string.settings_battery_btn)
        }
        db.btnBatteryOpt.setTextColor(
            ContextCompat.getColor(this, if (exempted) R.color.hud_green else R.color.hud_amber)
        )
        db.btnBatteryOpt.setOnClickListener {
            promptBatteryOptimizationExemption()
        }

        // Accessibility Service status & settings shortcut
        val accEnabled = com.jarvis.assistant.service.JarvisAccessibilityService.isEnabled
        db.btnAccessibility.text = if (accEnabled) {
            getString(R.string.settings_accessibility_ok)
        } else {
            getString(R.string.settings_accessibility_btn)
        }
        db.btnAccessibility.setTextColor(
            ContextCompat.getColor(this, if (accEnabled) R.color.hud_green else R.color.hud_amber)
        )
        db.btnAccessibility.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(
                    this,
                    "Find & enable \"JARVIS App Control\"",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Unable to open Accessibility settings", Toast.LENGTH_SHORT).show()
            }
        }

        // Floating Overlay Bubble permission status & shortcut
        val overlayGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        db.btnOverlayPerm.text = if (overlayGranted) {
            getString(R.string.settings_overlay_ok)
        } else {
            getString(R.string.settings_overlay_btn)
        }
        db.btnOverlayPerm.setTextColor(
            ContextCompat.getColor(this, if (overlayGranted) R.color.hud_green else R.color.hud_amber)
        )
        db.btnOverlayPerm.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    val overlayIntent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(overlayIntent)
                } catch (_: Exception) {
                    Toast.makeText(this, "Unable to open Overlay settings", Toast.LENGTH_SHORT).show()
                }
            }
        }

        db.btnClearKey.setOnClickListener {
            prefs.apiKey = ""
            db.etApiKey.setText("")
            db.tvKeyStatus.text = "API key cleared."
            Toast.makeText(this, "API key cleared", Toast.LENGTH_SHORT).show()
        }

        db.btnCancel.setOnClickListener { dialog.dismiss() }

        db.btnSave.setOnClickListener {
            val newKey = db.etApiKey.text.toString().trim()
            val newModel = JarvisPrefs.normalizeModelId(db.etModelName.text.toString())
                .ifBlank { JarvisPrefs.DEFAULT_MODEL_NAME }

            prefs.apiKey = newKey
            prefs.modelName = newModel
            prefs.autoListenOnOpen = db.switchAutoListen.isChecked
            prefs.soundEffectsEnabled = db.switchSfx.isChecked
            prefs.ttsVoiceName = selectedVoiceName
            prefs.ttsPitch = previewPitch
            prefs.ttsSpeed = previewSpeed
            prefs.elevenLabsApiKey = db.etElevenKey.text.toString().trim()
            prefs.elevenLabsVoiceId = db.etElevenVoiceId.text.toString().trim()
                .ifBlank { ElevenLabsClient.DEFAULT_VOICE_ID }
            prefs.languageTag = if (db.rbHindi.isChecked) JarvisPrefs.LANG_HI_IN else JarvisPrefs.LANG_EN_IN
            configureTtsLanguage()
            updateSystemLine()

            val wakeDesired = db.switchWakeWord.isChecked
            if (wakeDesired != prefs.wakeWordEnabled) {
                enableWakeWordService(wakeDesired)
            } else {
                updateChips()
            }

            if (newKey.isNotBlank() && currentHudState == HudState.ERROR) {
                updateHudState(HudState.IDLE, "READY")
                setSubtitle("Settings saved ($newModel). Bolne ke liye center core par tap karein.", null)
            }
            Toast.makeText(this, "Settings locked • $newModel", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun showVoicePickerDialog(
        tts: TextToSpeech,
        currentVoiceName: String,
        onSelected: (String) -> Unit
    ) {
        val sortedVoices = JarvisVoicePicker.getSortedDisplayVoices(tts)
        val labels = mutableListOf("Auto (Best Deep Male • en-GB / hi-in-x-hid)")
        val values = mutableListOf("")

        sortedVoices.forEach { voice ->
            labels.add(JarvisVoicePicker.formatVoiceLabel(voice))
            values.add(voice.name)
        }

        val checkedIdx = values.indexOfFirst { it.equals(currentVoiceName, ignoreCase = true) }
            .coerceAtLeast(0)

        val pickerDialog = androidx.appcompat.app.AlertDialog.Builder(this, R.style.Theme_JarvisHud_Dialog)
            .setTitle("Select TTS Voice (${sortedVoices.size})")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { picker, which ->
                onSelected(values[which])
                picker.dismiss()
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .create()
        pickerDialog.window?.setBackgroundDrawableResource(R.drawable.bg_hud_panel)
        pickerDialog.show()
    }

    private fun showModelPickerDialog(
        models: List<String>,
        currentInput: String,
        onSelected: (String) -> Unit
    ) {
        val currentClean = JarvisPrefs.normalizeModelId(currentInput)
        val verifiedClean = prefs.lastVerifiedModel
        val labels = models.map { model ->
            val tags = mutableListOf<String>()
            if (model.equals(verifiedClean, ignoreCase = true)) tags.add("LOCKED OK")
            if (model.equals(currentClean, ignoreCase = true)) tags.add("CURRENT")
            if (tags.isEmpty()) model else "$model  [${tags.joinToString(" • ")}]"
        }.toTypedArray()

        val checkedIdx = models.indexOfFirst { it.equals(currentClean, ignoreCase = true) }

        val pickerDialog = androidx.appcompat.app.AlertDialog.Builder(this, R.style.Theme_JarvisHud_Dialog)
            .setTitle("Select Gemini Model (${models.size})")
            .setSingleChoiceItems(labels, checkedIdx) { picker, which ->
                onSelected(models[which])
                picker.dismiss()
            }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .create()
        pickerDialog.window?.setBackgroundDrawableResource(R.drawable.bg_hud_panel)
        pickerDialog.show()
    }

    private fun showNotesDialog() {
        mainHandler.removeCallbacks(autoListenRunnable)
        isModalDialogOpen = true

        val dialog = Dialog(this, R.style.Theme_JarvisHud_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val db = DialogNotesBinding.inflate(layoutInflater)
        dialog.setContentView(db.root)
        dialog.setOnDismissListener { isModalDialogOpen = false }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        lateinit var refreshNotes: () -> Unit
        val adapter = NotesAdapter { item ->
            prefs.deleteNote(item.id)
            refreshNotes()
            updateNotesBadge()
        }

        db.rvNotes.layoutManager = LinearLayoutManager(this)
        db.rvNotes.adapter = adapter

        refreshNotes = {
            val notes = prefs.getNotes()
            adapter.submitList(notes)
            db.tvNotesCount.text = "${notes.size} NOTE${if (notes.size == 1) "" else "S"}"
            db.tvEmptyNotes.visibility = if (notes.isEmpty()) View.VISIBLE else View.GONE
            db.rvNotes.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE
        }
        refreshNotes()

        db.btnAddNote.setOnClickListener {
            val text = db.etNewNote.text.toString().trim()
            if (text.isNotEmpty()) {
                prefs.addNote(text)
                db.etNewNote.setText("")
                refreshNotes()
                updateNotesBadge()
            }
        }

        db.btnReadAloud.setOnClickListener {
            val notes = prefs.getNotes()
            if (notes.isEmpty()) {
                speakText("सर, अभी कोई नोट सेव नहीं है।")
            } else {
                val summary = notes.take(5).mapIndexed { i, n -> "${i + 1}: ${n.text}" }.joinToString(". ")
                speakText("आपके पास ${notes.size} नोट्स हैं। $summary")
            }
        }

        db.btnClearNotes.setOnClickListener {
            prefs.clearNotes()
            refreshNotes()
            updateNotesBadge()
        }

        db.btnCloseNotes.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_WAKE_TRIGGERED = "com.jarvis.assistant.EXTRA_WAKE_TRIGGERED"
        const val EXTRA_INITIAL_COMMAND = "com.jarvis.assistant.EXTRA_INITIAL_COMMAND"
        private const val AUTO_LISTEN_DELAY_MS = 300L
    }
}
