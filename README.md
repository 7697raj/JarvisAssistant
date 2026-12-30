# J.A.R.V.I.S. AI Assistant (Android)

Native Android (Kotlin + Gradle) Iron Man inspired voice assistant powered by **Gemini 2.5 Flash**.

## Features
- **Full-Screen Iron Man HUD UI** (`#030B14`): Custom hardware-accelerated `Canvas` view (`JarvisHudView`) with glowing cyan rotating arcs, degree ticks, radar sweep, audio-reactive waveform ring, and a pulsing Arc Reactor center core that shifts color by state (`IDLE`, `LISTENING`, `THINKING`, `SPEAKING`, `ERROR`).
- **Live Hindi/English Subtitles**: Displays recognized speech and JARVIS responses in real time.
- **Wake-Word Foreground Service**: Toggleable background service (`foregroundServiceType="microphone"`) listening for `"Jarvis"` / `"जार्विस"` with notification controls (`Open HUD` / `Stop`), trailing command extraction, wake-lock pulse, and battery-optimization exemption prompt.
- **Voice Pipeline**: Built-in Android `SpeechRecognizer` and `TextToSpeech` configured for Hindi (`hi-IN`) and English (`en-IN`). Tap the center core anytime to speak or interrupt.
- **Gemini 2.5 Flash Brain**: Securely stores the user's API key via `EncryptedSharedPreferences` (with `MODE_PRIVATE` fallback) and sends speech + saved notes to `gemini-2.5-flash` expecting strict JSON:
  `{"reply": "...", "action": "none" | "save_note" | "read_notes" | "call_number" | "open_url" | "open_app", "data": "..."}`
- **Device Actions**: `save_note`, `read_notes`, `call_number` (`ACTION_CALL` / `ACTION_DIAL`), `open_url` (`ACTION_VIEW`), and `open_app` (package launch & Hindi/English app aliases).
- **CI Build Workflow**: Includes `.github/workflows/build.yml` to build and upload `app-debug.apk` on GitHub Actions.

## Quick Setup
1. **[Download app-debug.apk](https://github.com/7697raj/JarvisAssistant/raw/main/releases/app-debug.apk)** (`6.6 MB`) and install it on your Android device (Android 8.0 / API 26+).
2. Open **SETTINGS**, enter your Google AI Studio Gemini API key, and tap **SAVE**.
3. Grant microphone (and notification/phone) permissions when prompted.
4. Tap the center Arc Reactor core to speak, or enable **WAKE: ON** and tap **BATTERY** to allow background wake-word listening.

## Build Locally
```bash
chmod +x gradlew
./gradlew assembleDebug
```
The APK will be generated at `app/build/outputs/apk/debug/app-debug.apk`.
