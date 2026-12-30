package com.jarvis.assistant.actions

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jarvis.assistant.data.JarvisAction
import com.jarvis.assistant.data.JarvisPrefs
import com.jarvis.assistant.data.JarvisResponse

data class ActionResult(
    val statusBadge: String,
    val displayText: String,
    val speechText: String,
    val notesChanged: Boolean = false
)

class ActionExecutor(
    private val context: Context,
    private val prefs: JarvisPrefs
) {

    fun execute(response: JarvisResponse): ActionResult {
        return when (response.action) {
            JarvisAction.NONE -> ActionResult(
                statusBadge = "REPLY",
                displayText = response.reply,
                speechText = response.reply
            )

            JarvisAction.SAVE_NOTE -> handleSaveNote(response)
            JarvisAction.READ_NOTES -> handleReadNotes(response)
            JarvisAction.CALL_NUMBER -> handleCallNumber(response)
            JarvisAction.OPEN_URL -> handleOpenUrl(response)
            JarvisAction.OPEN_APP -> handleOpenApp(response)
        }
    }

    private fun handleSaveNote(response: JarvisResponse): ActionResult {
        val noteText = response.data.trim()
        return if (noteText.isNotEmpty()) {
            prefs.addNote(noteText)
            ActionResult(
                statusBadge = "SAVE_NOTE",
                displayText = "${response.reply}\n[Note saved: \"$noteText\"]",
                speechText = response.reply,
                notesChanged = true
            )
        } else {
            ActionResult(
                statusBadge = "NOTE_EMPTY",
                displayText = response.reply,
                speechText = response.reply
            )
        }
    }

    private fun handleReadNotes(response: JarvisResponse): ActionResult {
        val notes = prefs.getNotes()
        if (notes.isEmpty()) {
            val emptyMsg = "सर, अभी कोई नोट सेव नहीं है।"
            return ActionResult(
                statusBadge = "READ_NOTES",
                displayText = emptyMsg,
                speechText = emptyMsg
            )
        }
        val listed = notes.take(10).mapIndexed { idx, note ->
            "${idx + 1}. ${note.text}"
        }.joinToString("\n")
        val speakSummary = notes.take(5).mapIndexed { idx, note ->
            "${idx + 1}: ${note.text}"
        }.joinToString(". ")
        val speech = "आपके पास ${notes.size} नोट्स हैं। $speakSummary"
        return ActionResult(
            statusBadge = "READ_NOTES (${notes.size})",
            displayText = "${response.reply}\n$listed",
            speechText = speech
        )
    }

    private fun handleCallNumber(response: JarvisResponse): ActionResult {
        val sanitized = response.data.replace(Regex("[^0-9+*#]"), "")
        if (sanitized.isBlank()) {
            return ActionResult(
                statusBadge = "CALL_FAILED",
                displayText = "${response.reply}\n[Valid phone number not provided]",
                speechText = response.reply
            )
        }

        val hasCallPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val intentAction = if (hasCallPermission) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(intentAction, Uri.parse("tel:$sanitized")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            context.startActivity(intent)
            val mode = if (hasCallPermission) "Calling" else "Dialer opened"
            ActionResult(
                statusBadge = "CALL_NUMBER",
                displayText = "${response.reply}\n[$mode: $sanitized]",
                speechText = response.reply
            )
        } catch (e: Exception) {
            // Fallback to ACTION_DIAL if direct call fails
            try {
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$sanitized")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(dialIntent)
                ActionResult(
                    statusBadge = "DIAL_NUMBER",
                    displayText = "${response.reply}\n[Dialer opened: $sanitized]",
                    speechText = response.reply
                )
            } catch (_: Exception) {
                ActionResult(
                    statusBadge = "CALL_ERROR",
                    displayText = "कॉल शुरू नहीं हो सकी: ${e.message}",
                    speechText = "माफ कीजिए सर, कॉल शुरू नहीं हो सकी।"
                )
            }
        }
    }

    private fun handleOpenUrl(response: JarvisResponse): ActionResult {
        var url = response.data.trim()
        if (url.isEmpty()) {
            return ActionResult(
                statusBadge = "URL_EMPTY",
                displayText = response.reply,
                speechText = response.reply
            )
        }
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            url = "https://$url"
        }

        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ActionResult(
                statusBadge = "OPEN_URL",
                displayText = "${response.reply}\n[Opening: $url]",
                speechText = response.reply
            )
        } catch (e: Exception) {
            ActionResult(
                statusBadge = "URL_ERROR",
                displayText = "वेबसाइट नहीं खुल सकी: $url",
                speechText = "माफ कीजिए सर, यह वेबसाइट नहीं खुल सकी।"
            )
        }
    }

    private fun handleOpenApp(response: JarvisResponse): ActionResult {
        val rawTarget = response.data.trim()
        if (rawTarget.isEmpty()) {
            return ActionResult(
                statusBadge = "APP_EMPTY",
                displayText = response.reply,
                speechText = response.reply
            )
        }

        val pm = context.packageManager

        // Special case for Android Settings
        if (rawTarget.equals("settings", ignoreCase = true) || rawTarget.contains("सेटिंग")) {
            val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return ActionResult(
                statusBadge = "OPEN_APP",
                displayText = "${response.reply}\n[Opened: Settings]",
                speechText = response.reply
            )
        }

        // 1) Try direct package launch
        pm.getLaunchIntentForPackage(rawTarget)?.let { direct ->
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(direct)
            return ActionResult(
                statusBadge = "OPEN_APP",
                displayText = "${response.reply}\n[Launched: $rawTarget]",
                speechText = response.reply
            )
        }

        // 2) Normalize Hindi/English aliases
        val query = resolveAlias(rawTarget.lowercase())

        // 3) Match launchable installed apps by label or package name
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, 0)

        val matched = apps.firstOrNull { resolveInfo ->
            val label = resolveInfo.loadLabel(pm).toString().lowercase()
            val pkg = resolveInfo.activityInfo.packageName.lowercase()
            label == query || pkg == query
        } ?: apps.firstOrNull { resolveInfo ->
            val label = resolveInfo.loadLabel(pm).toString().lowercase()
            val pkg = resolveInfo.activityInfo.packageName.lowercase()
            label.contains(query) || pkg.contains(query)
        }

        return if (matched != null) {
            val pkg = matched.activityInfo.packageName
            val label = matched.loadLabel(pm).toString()
            val launchIntent = pm.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launchIntent != null) {
                context.startActivity(launchIntent)
                ActionResult(
                    statusBadge = "OPEN_APP",
                    displayText = "${response.reply}\n[Launched: $label]",
                    speechText = response.reply
                )
            } else {
                ActionResult(
                    statusBadge = "APP_ERROR",
                    displayText = "ऐप लॉन्च नहीं हो सका: $rawTarget",
                    speechText = "माफ कीजिए सर, $rawTarget लॉन्च नहीं हो सका।"
                )
            }
        } else {
            val notFound = "सर, मुझे '$rawTarget' ऐप फ़ोन में नहीं मिला।"
            ActionResult(
                statusBadge = "APP_NOT_FOUND",
                displayText = notFound,
                speechText = notFound
            )
        }
    }

    private fun resolveAlias(lower: String): String = when {
        lower.contains("यूट्यूब") || lower.contains("youtube") -> "youtube"
        lower.contains("व्हाट्सएप") || lower.contains("whatsapp") || lower.contains("whats app") -> "whatsapp"
        lower.contains("इंस्टाग्राम") || lower.contains("instagram") -> "instagram"
        lower.contains("क्रोम") || lower.contains("chrome") -> "chrome"
        lower.contains("कैमरा") || lower.contains("camera") -> "camera"
        lower.contains("मैप्स") || lower.contains("मैप") || lower.contains("maps") -> "maps"
        lower.contains("कैलकुलेटर") || lower.contains("calculator") -> "calculator"
        lower.contains("स्पॉटिफाई") || lower.contains("spotify") -> "spotify"
        lower.contains("फ़ोन") || lower.contains("फोन") || lower.contains("dialer") -> "phone"
        lower.contains("घड़ी") || lower.contains("अलार्म") || lower.contains("clock") -> "clock"
        else -> lower
    }
}
