package com.jarvis.assistant.brain

import com.jarvis.assistant.data.JarvisAction
import com.jarvis.assistant.data.JarvisPrefs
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
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GeminiCallResult(
    val response: JarvisResponse,
    val usedModel: String,
    val autoSwitchedFrom: String? = null,
    val discoveredModels: List<String> = emptyList()
)

private sealed class HttpCallOutcome {
    data class Success(val body: String) : HttpCallOutcome()
    data class HttpError(val code: Int, val apiMessage: String) : HttpCallOutcome()
    data class Failure(val error: Exception) : HttpCallOutcome()
}

class GeminiClient {

    /**
     * Calls the currently locked/configured model first and NEVER reverts to a higher-version
     * model when the active model succeeds. Only if the active model returns HTTP 503 (High Demand),
     * 429 (Rate Limit), or 404 (Not Found) does it walk through discovered Gemini Flash/Lite models,
     * returning the first working model so the caller can lock onto it.
     */
    suspend fun askJarvis(
        apiKey: String,
        modelName: String,
        userText: String,
        savedNotesSummary: String,
        languageTag: String,
        cachedModels: List<String> = emptyList()
    ): Result<GeminiCallResult> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException("Gemini API key missing. Settings mein key save karein.")
            )
        }

        val initialModel = JarvisPrefs.normalizeModelId(modelName)
            .ifBlank { JarvisPrefs.DEFAULT_MODEL_NAME }

        val systemPrompt = buildSystemPrompt(savedNotesSummary, languageTag)
        val requestBody = buildGenerateBody(systemPrompt, userText)

        // 1) Always try the active/locked model first (sticky behavior).
        val firstAttempt = executeGenerateContent(cleanKey, initialModel, requestBody)
        when (firstAttempt) {
            is HttpCallOutcome.Success -> {
                return@withContext parseSuccess(firstAttempt.body, initialModel, null, emptyList())
            }

            is HttpCallOutcome.Failure -> {
                return@withContext Result.failure(firstAttempt.error)
            }

            is HttpCallOutcome.HttpError -> {
                if (firstAttempt.code !in FAILOVER_STATUS_CODES) {
                    return@withContext Result.failure(
                        RuntimeException(formatHttpError(initialModel, firstAttempt.code, firstAttempt.apiMessage))
                    )
                }
            }
        }

        val firstCode = firstAttempt.code
        val firstErrMsg = formatHttpError(initialModel, firstCode, firstAttempt.apiMessage)

        // 2) Active model hit 503 / 429 / 404 -> discover available Gemini Flash/Lite models and fail over.
        val discoveryResult = discoverModelsInternal(cleanKey)
        val liveModels = discoveryResult.getOrNull().orEmpty()
        val combinedPool = if (liveModels.isNotEmpty()) {
            liveModels
        } else {
            cachedModels
        }

        val candidates = combinedPool
            .map { JarvisPrefs.normalizeModelId(it) }
            .filter { it.isNotBlank() && !it.equals(initialModel, ignoreCase = true) }
            .distinctBy { it.lowercase() }

        if (candidates.isEmpty()) {
            val discoveryErr = discoveryResult.exceptionOrNull()?.message
            val detail = if (!discoveryErr.isNullOrBlank()) " ($discoveryErr)" else ""
            return@withContext Result.failure(
                RuntimeException("$firstErrMsg कोई दूसरा उपलब्ध Gemini मॉडल नहीं मिला$detail।")
            )
        }

        val attempted = mutableListOf(initialModel)
        var lastErrorMsg = firstErrMsg

        for (candidate in candidates.take(MAX_AUTO_RETRIES)) {
            attempted.add(candidate)
            when (val retry = executeGenerateContent(cleanKey, candidate, requestBody)) {
                is HttpCallOutcome.Success -> {
                    return@withContext parseSuccess(
                        rawEnvelope = retry.body,
                        usedModel = candidate,
                        autoSwitchedFrom = initialModel,
                        discoveredModels = liveModels
                    )
                }

                is HttpCallOutcome.Failure -> {
                    return@withContext Result.failure(retry.error)
                }

                is HttpCallOutcome.HttpError -> {
                    lastErrorMsg = formatHttpError(candidate, retry.code, retry.apiMessage)
                    if (retry.code !in FAILOVER_STATUS_CODES) {
                        return@withContext Result.failure(RuntimeException(lastErrorMsg))
                    }
                    // Continue to next available Flash/Lite model on 503 / 429 / 404
                }
            }
        }

        val availableHint = candidates.take(5).joinToString(", ")
        Result.failure(
            RuntimeException(
                "Tried: ${attempted.joinToString(" → ")}. $lastErrorMsg Available: $availableHint"
            )
        )
    }

    /**
     * Queries GET .../v1beta/models?key=... and returns all compatible Gemini generateContent models,
     * ranked with stable Gemini Flash and Flash-Lite models first.
     */
    suspend fun discoverAvailableModels(apiKey: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            val cleanKey = apiKey.trim()
            if (cleanKey.isBlank()) {
                return@withContext Result.failure(IllegalStateException("Pehle API key enter karein."))
            }
            discoverModelsInternal(cleanKey)
        }

    private fun discoverModelsInternal(apiKey: String): Result<List<String>> {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val url = URL("$BASE_URL/models?key=$encodedKey")
        var conn: HttpURLConnection? = null
        return try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 15_000
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }.orEmpty()

            if (code !in 200..299) {
                val apiMsg = extractErrorMessage(body)
                return Result.failure(
                    RuntimeException("Model list failed ($code)${if (apiMsg.isNotBlank()) ": $apiMsg" else ""}")
                )
            }

            val modelsArray = JSONObject(body).optJSONArray("models") ?: JSONArray()
            val eligible = mutableListOf<String>()

            for (i in 0 until modelsArray.length()) {
                val obj = modelsArray.optJSONObject(i) ?: continue
                val rawName = obj.optString("name", "")
                val modelId = JarvisPrefs.normalizeModelId(rawName)
                if (modelId.isBlank()) continue

                val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGenerate = false
                for (m in 0 until methods.length()) {
                    if (methods.optString(m) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
                if (!supportsGenerate) continue

                val lower = modelId.lowercase()
                if (EXCLUDED_KEYWORDS.any { lower.contains(it) }) continue

                eligible.add(modelId)
            }

            val ranked = eligible.distinctBy { it.lowercase() }
                .sortedWith(modelPriorityComparator())
            Result.success(ranked)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun modelPriorityComparator(): Comparator<String> {
        // Prefer Gemini Flash / Flash-Lite stable models, then higher version, then full Flash over Lite
        return compareByDescending<String> { modelTier(it) }
            .thenByDescending { isStableRelease(it) }
            .thenByDescending { if (it.lowercase().contains("-lite")) 0 else 1 }
            .thenByDescending { extractVersionComponent(it, 0) }
            .thenByDescending { extractVersionComponent(it, 1) }
            .thenByDescending { extractVersionComponent(it, 2) }
            .thenByDescending { if (it.lowercase().contains("latest")) 1 else 0 }
            .thenBy { it.length }
    }

    private fun modelTier(modelId: String): Int {
        val lower = modelId.lowercase()
        val isGemini = lower.startsWith("gemini-")
        val isFlash = lower.contains("flash")
        val isLite = lower.contains("lite")
        return when {
            isGemini && isFlash && !isLite -> 4
            isGemini && isFlash && isLite -> 3
            isFlash -> 2
            isGemini -> 1
            else -> 0
        }
    }

    private fun isStableRelease(modelId: String): Int {
        val lower = modelId.lowercase()
        val isUnstable = lower.contains("preview") ||
            lower.contains("exp") ||
            lower.contains("alpha") ||
            lower.contains("beta") ||
            lower.contains("tuning")
        return if (isUnstable) 0 else 1
    }

    private fun extractVersionComponent(modelId: String, index: Int): Int {
        val match = VERSION_REGEX.find(modelId.lowercase()) ?: return 0
        return match.groupValues.getOrNull(index + 1)?.toIntOrNull() ?: 0
    }

    private fun executeGenerateContent(
        apiKey: String,
        modelId: String,
        bodyJson: String
    ): HttpCallOutcome {
        val cleanModel = JarvisPrefs.normalizeModelId(modelId)
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        // Guaranteed single models/ segment with no duplicate prefix
        val endpoint = "$BASE_URL/models/$cleanModel:generateContent?key=$encodedKey"

        var conn: HttpURLConnection? = null
        return try {
            val url = URL(endpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 25_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(bodyJson)
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }.orEmpty()

            if (code in 200..299) {
                HttpCallOutcome.Success(responseText)
            } else {
                HttpCallOutcome.HttpError(code, extractErrorMessage(responseText))
            }
        } catch (e: Exception) {
            HttpCallOutcome.Failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun buildSystemPrompt(savedNotesSummary: String, languageTag: String): String {
        val now = SimpleDateFormat("EEEE, dd MMM yyyy HH:mm", Locale.ENGLISH).format(Date())
        return """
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
               {"reply": "...", "action": "none" | "save_note" | "read_notes" | "call_number" | "open_url" | "open_app" | "close_app" | "prepare_whatsapp_message", "data": "..."}
            4. Action guidelines:
               - "save_note": when the user asks to save/remember a note. Put the clean note text in "data".
               - "read_notes": when the user asks to read/list saved notes. Set "data" to "".
               - "call_number": when the user asks to call a phone number. Put only digits/+ in "data". If no number was given, set action to "none" and ask for the number.
               - "open_url": when the user asks to open a website/URL. Put the full https:// URL in "data".
               - "open_app": when the user asks to open an installed app (e.g., YouTube, WhatsApp, Chrome, Camera, Settings, Maps, Calculator). Put the app name or Android package name in "data".
               - "close_app": when the user asks to close/exit the current app or go home (e.g., "WhatsApp बंद करो", "close app", "app band karo"). Put the app name or "" in "data".
               - "prepare_whatsapp_message": when the user asks to send a WhatsApp message to someone. Put JSON object {"recipient_name": "...", "message_text": "..."} in "data". Never say the message has already been sent; the app will ask the user for voice confirmation first.
               - "none": for normal questions, conversations, math, time, or when answering from saved notes directly. Set "data" to "".
        """.trimIndent()
    }

    private fun buildGenerateBody(systemPrompt: String, userText: String): String {
        return JSONObject().apply {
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
                    put("maxOutputTokens", 1024)
                    put("responseMimeType", "application/json")
                }
            )
        }.toString()
    }

    private fun parseSuccess(
        rawEnvelope: String,
        usedModel: String,
        autoSwitchedFrom: String?,
        discoveredModels: List<String>
    ): Result<GeminiCallResult> {
        val rawModelText = extractModelText(rawEnvelope)
        if (rawModelText.isBlank()) {
            return Result.failure(RuntimeException("Gemini ($usedModel) ne khali jawab diya."))
        }
        return Result.success(
            GeminiCallResult(
                response = parseJarvisJson(rawModelText),
                usedModel = usedModel,
                autoSwitchedFrom = autoSwitchedFrom,
                discoveredModels = discoveredModels
            )
        )
    }

    private fun formatHttpError(modelId: String, code: Int, apiMsg: String): String {
        return when (code) {
            400, 403 -> "API key invalid ya permission denied ($code)."
            404 -> "Model $modelId उपलब्ध नहीं मिला (404)."
            429 -> "Model $modelId rate limit hit (429)."
            503 -> "Model $modelId overloaded / high demand (503)."
            else -> if (apiMsg.isNotBlank()) "Gemini error ($code): $apiMsg" else "Gemini HTTP error $code"
        }
    }

    private fun extractErrorMessage(responseText: String): String {
        return try {
            JSONObject(responseText).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) {
            ""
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
                val data = when (val rawData = obj.opt("data")) {
                    is JSONObject -> rawData.toString()
                    is String -> rawData.trim()
                    null, JSONObject.NULL -> ""
                    else -> rawData.toString().trim()
                }
                JarvisResponse(reply = reply, action = action, data = data)
            } catch (_: Exception) {
                JarvisResponse(reply = cleaned, action = JarvisAction.NONE, data = "")
            }
        } else {
            JarvisResponse(reply = cleaned, action = JarvisAction.NONE, data = "")
        }
    }

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        private const val MAX_AUTO_RETRIES = 8
        private val FAILOVER_STATUS_CODES = setOf(404, 429, 503)

        private val VERSION_REGEX = Regex("gemini-(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?")
        private val EXCLUDED_KEYWORDS = listOf(
            "embedding",
            "aqa",
            "imagen",
            "veo",
            "tts",
            "audio",
            "live",
            "robotics",
            "computer-use",
            "image-generation",
            "-image",
            "bisheng",
            "learnlm"
        )
    }
}
