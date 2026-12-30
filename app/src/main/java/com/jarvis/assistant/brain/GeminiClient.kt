package com.jarvis.assistant.brain

import com.jarvis.assistant.data.JarvisAction
import com.jarvis.assistant.data.JarvisResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class GeminiClient {

    suspend fun askJarvis(
        apiKey: String,
        userText: String,
        savedNotesSummary: String,
        languageTag: String
    ): Result<JarvisResponse> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException("Gemini API key missing. Settings mein key save karein.")
            )
        }

        val now = SimpleDateFormat("EEEE, dd MMM yyyy HH:mm", Locale.ENGLISH).format(Date())
        val systemPrompt = """
            You are J.A.R.V.I.S., Tony Stark's intelligent personal AI assistant running on an Android phone in India.
            Current local time: $now.
            Preferred UI language: $languageTag.

            Saved user notes:
            $savedNotesSummary

            RULES:
            1. Reply concisely in Hindi (Devanagari script, 1-2 short natural sentences suitable for TextToSpeech).
               Address the user warmly as "सर" when natural. If a technical name, URL, or app name is needed, keep it simple.
            2. You MUST return STRICT, VALID JSON ONLY — no markdown fences, no commentary outside JSON.
            3. Use this exact JSON schema:
               {"reply": "...", "action": "none" | "save_note" | "read_notes" | "call_number" | "open_url" | "open_app", "data": "..."}
            4. Action guidelines:
               - "save_note": when the user asks to save/remember a note. Put the clean note text in "data".
               - "read_notes": when the user asks to read/list saved notes. Set "data" to "".
               - "call_number": when the user asks to call a phone number. Put only digits/+ in "data". If no number was given, set action to "none" and ask for the number.
               - "open_url": when the user asks to open a website/URL. Put the full https:// URL in "data".
               - "open_app": when the user asks to open an installed app (e.g., YouTube, WhatsApp, Chrome, Camera, Settings, Maps, Calculator). Put the app name or Android package name in "data".
               - "none": for normal questions, conversations, math, time, or when answering from saved notes directly. Set "data" to "".
        """.trimIndent()

        var conn: HttpURLConnection? = null
        try {
            val url = URL(ENDPOINT)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 25_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val body = JSONObject().apply {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt))
                    )
                )
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", userText)))
                        }
                    )
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.4)
                        put("maxOutputTokens", 512)
                        put("responseMimeType", "application/json")
                    }
                )
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }.orEmpty()

            if (code !in 200..299) {
                val apiMsg = try {
                    JSONObject(responseText).optJSONObject("error")?.optString("message").orEmpty()
                } catch (_: Exception) {
                    ""
                }
                val friendly = when (code) {
                    400, 403 -> "API key invalid ya permission denied ($code)."
                    404 -> "Model gemini-2.5-flash उपलब्ध नहीं मिला ($code)."
                    429 -> "Rate limit hit ($code). कुछ देर बाद फिर कोशिश करें।"
                    else -> if (apiMsg.isNotBlank()) "Gemini error ($code): $apiMsg" else "Gemini HTTP error $code"
                }
                return@withContext Result.failure(RuntimeException(friendly))
            }

            val rawModelText = extractModelText(responseText)
            if (rawModelText.isBlank()) {
                return@withContext Result.failure(RuntimeException("Gemini ne khali jawab diya."))
            }

            Result.success(parseJarvisJson(rawModelText))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractModelText(rawEnvelope: String): String {
        val root = JSONObject(rawEnvelope)
        val candidates = root.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return ""
        val parts = content.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            // Skip any thinking parts if ever present
            if (part.optBoolean("thought", false)) continue
            val text = part.optString("text", "")
            if (text.isNotBlank()) sb.append(text)
        }
        return sb.toString().trim()
    }

    private fun parseJarvisJson(modelText: String): JarvisResponse {
        val cleaned = modelText
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val jsonSlice = if (cleaned.startsWith("{") && cleaned.endsWith("}")) {
            cleaned
        } else {
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start != -1 && end > start) cleaned.substring(start, end + 1) else ""
        }

        return if (jsonSlice.isNotEmpty()) {
            try {
                val obj = JSONObject(jsonSlice)
                val reply = obj.optString("reply", "").ifBlank { "जी सर।" }
                val action = JarvisAction.fromWire(obj.optString("action", "none"))
                val data = obj.optString("data", "").trim()
                JarvisResponse(reply = reply, action = action, data = data)
            } catch (_: Exception) {
                JarvisResponse(reply = cleaned, action = JarvisAction.NONE, data = "")
            }
        } else {
            JarvisResponse(reply = cleaned, action = JarvisAction.NONE, data = "")
        }
    }

    companion object {
        private const val ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
    }
}
