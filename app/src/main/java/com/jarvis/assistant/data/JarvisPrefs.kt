package com.jarvis.assistant.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stores the Gemini API key in EncryptedSharedPreferences (with graceful fallback
 * to MODE_PRIVATE SharedPreferences on devices with broken Keystore implementations)
 * and persists notes and assistant settings in SharedPreferences.
 */
class JarvisPrefs(context: Context) {

    private val appContext = context.applicationContext

    private val securePrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                PREFS_SECURE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            appContext.getSharedPreferences(PREFS_SECURE_FALLBACK, Context.MODE_PRIVATE)
        }
    }

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var apiKey: String
        get() = securePrefs.getString(KEY_API_KEY, "").orEmpty().trim()
        set(value) {
            securePrefs.edit().putString(KEY_API_KEY, value.trim()).apply()
        }

    var modelName: String
        get() {
            val saved = normalizeModelId(prefs.getString(KEY_MODEL_NAME, DEFAULT_MODEL_NAME).orEmpty())
            return saved.ifBlank { DEFAULT_MODEL_NAME }
        }
        set(value) {
            val clean = normalizeModelId(value)
            prefs.edit().putString(KEY_MODEL_NAME, clean.ifBlank { DEFAULT_MODEL_NAME }).apply()
        }

    var languageTag: String
        get() = prefs.getString(KEY_LANGUAGE, LANG_HI_IN) ?: LANG_HI_IN
        set(value) {
            prefs.edit().putString(KEY_LANGUAGE, value).apply()
        }

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, value).apply()
        }

    fun getNotes(): List<NoteItem> {
        val raw = prefs.getString(KEY_NOTES_JSON, "[]").orEmpty()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("text", "").trim()
                    if (text.isNotEmpty()) {
                        add(
                            NoteItem(
                                id = obj.optLong("id", i.toLong()),
                                text = text,
                                timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                            )
                        )
                    }
                }
            }.sortedByDescending { it.timestamp }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addNote(text: String): NoteItem {
        val clean = text.trim()
        val item = NoteItem(
            id = System.currentTimeMillis(),
            text = clean,
            timestamp = System.currentTimeMillis()
        )
        val updated = listOf(item) + getNotes()
        persistNotes(updated)
        return item
    }

    fun deleteNote(id: Long) {
        val updated = getNotes().filterNot { it.id == id }
        persistNotes(updated)
    }

    fun clearNotes() {
        persistNotes(emptyList())
    }

    fun formatNotesForPrompt(): String {
        val notes = getNotes()
        if (notes.isEmpty()) return "No saved notes."
        return notes.take(25).mapIndexed { idx, note ->
            "${idx + 1}. ${note.text}"
        }.joinToString("\n")
    }

    private fun persistNotes(notes: List<NoteItem>) {
        val arr = JSONArray()
        notes.forEach { note ->
            val obj = JSONObject().apply {
                put("id", note.id)
                put("text", note.text)
                put("timestamp", note.timestamp)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_NOTES_JSON, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_SECURE_NAME = "jarvis_secure_prefs"
        private const val PREFS_SECURE_FALLBACK = "jarvis_secure_fallback"
        private const val PREFS_NAME = "jarvis_prefs"

        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL_NAME = "gemini_model_name"
        private const val KEY_LANGUAGE = "speech_language"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_NOTES_JSON = "saved_notes_json"

        const val DEFAULT_MODEL_NAME = "gemini-2.5-flash"
        const val LANG_HI_IN = "hi-IN"
        const val LANG_EN_IN = "en-IN"

        /**
         * Strips whitespace, leading slashes, duplicate `models/` prefixes,
         * and any accidental `:generateContent` suffix.
         */
        fun normalizeModelId(raw: String): String {
            var clean = raw.trim()
            while (clean.startsWith("/")) {
                clean = clean.removePrefix("/").trim()
            }
            while (clean.startsWith("models/", ignoreCase = true)) {
                clean = clean.substring("models/".length).trim()
            }
            val colonIdx = clean.indexOf(':')
            if (colonIdx > 0) {
                clean = clean.substring(0, colonIdx).trim()
            }
            return clean
        }
    }
}
