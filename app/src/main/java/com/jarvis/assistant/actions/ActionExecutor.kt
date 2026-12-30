package com.jarvis.assistant.actions

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jarvis.assistant.data.JarvisAction
import com.jarvis.assistant.data.JarvisPrefs
import com.jarvis.assistant.data.JarvisResponse
import com.jarvis.assistant.service.JarvisAccessibilityService
import org.json.JSONObject
import java.net.URLEncoder

data class PendingWhatsAppConfirmation(
    val recipientName: String,
    val messageText: String,
    val phoneDigits: String
)

data class ActionResult(
    val statusBadge: String,
    val displayText: String,
    val speechText: String,
    val notesChanged: Boolean = false,
    val handsOffToExternalApp: Boolean = false,
    val pendingWhatsApp: PendingWhatsAppConfirmation? = null,
    val suppressLocalSpeech: Boolean = false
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
            JarvisAction.CLOSE_APP -> handleCloseApp(response)
            JarvisAction.PREPARE_WHATSAPP_MESSAGE -> handlePrepareWhatsAppMessage(response)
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
                speechText = response.reply,
                handsOffToExternalApp = true
            )
        } catch (e: Exception) {
            try {
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$sanitized")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(dialIntent)
                ActionResult(
                    statusBadge = "DIAL_NUMBER",
                    displayText = "${response.reply}\n[Dialer opened: $sanitized]",
                    speechText = response.reply,
                    handsOffToExternalApp = true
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
                speechText = response.reply,
                handsOffToExternalApp = true
            )
        } catch (_: Exception) {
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

        if (rawTarget.equals("settings", ignoreCase = true) || rawTarget.contains("सेटिंग")) {
            val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return ActionResult(
                statusBadge = "OPEN_APP",
                displayText = "${response.reply}\n[Opened: Settings]",
                speechText = response.reply,
                handsOffToExternalApp = true
            )
        }

        pm.getLaunchIntentForPackage(rawTarget)?.let { direct ->
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(direct)
            return ActionResult(
                statusBadge = "OPEN_APP",
                displayText = "${response.reply}\n[Launched: $rawTarget]",
                speechText = response.reply,
                handsOffToExternalApp = true
            )
        }

        val query = resolveAlias(rawTarget.lowercase())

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
                    speechText = response.reply,
                    handsOffToExternalApp = true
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

    private fun handleCloseApp(response: JarvisResponse): ActionResult {
        val accessibility = JarvisAccessibilityService.instance
        if (accessibility != null) {
            val ok = accessibility.closeForegroundApp()
            val msg = response.reply.ifBlank { "ठीक है सर, ऐप बंद कर दिया है।" }
            return ActionResult(
                statusBadge = if (ok) "CLOSE_APP" else "CLOSE_FAILED",
                displayText = if (ok) "$msg\n[Returned to Home screen]" else "ऐप बंद नहीं हो सका।",
                speechText = if (ok) msg else "माफ कीजिए सर, ऐप बंद नहीं हो सका।"
            )
        }

        // Graceful fallback if Accessibility service is not yet enabled
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(homeIntent)
            val msg = "सर, होम स्क्रीन पर लौट आया हूँ। पूरे कंट्रोल के लिए Settings में Accessibility चालू करें।"
            ActionResult(
                statusBadge = "CLOSE_APP_FALLBACK",
                displayText = msg,
                speechText = msg
            )
        } catch (_: Exception) {
            val msg = "सर, ऐप बंद करने के लिए Settings में JARVIS Accessibility Service चालू करें।"
            ActionResult(
                statusBadge = "ACCESSIBILITY_OFF",
                displayText = msg,
                speechText = msg
            )
        }
    }

    private fun handlePrepareWhatsAppMessage(response: JarvisResponse): ActionResult {
        val parsed = try {
            JSONObject(response.data)
        } catch (_: Exception) {
            return ActionResult(
                statusBadge = "WA_INVALID_DATA",
                displayText = "सर, नाम और मैसेज समझ नहीं आया। दोबारा बताएं।",
                speechText = "सर, नाम और मैसेज स्पष्ट नहीं मिला। कृपया दोबारा बोलें।"
            )
        }

        val recipientName = parsed.optString("recipient_name", "").trim()
        val messageText = parsed.optString("message_text", "").trim()

        if (recipientName.isBlank() || messageText.isBlank()) {
            val msg = "सर, कृपया बताएं कि किसे और क्या मैसेज भेजना है।"
            return ActionResult(
                statusBadge = "WA_MISSING_INFO",
                displayText = msg,
                speechText = msg
            )
        }

        // Check if recipientName is already a phone number
        val directDigits = recipientName.replace(Regex("[^0-9+]"), "")
        val resolvedPhone = if (directDigits.count { it.isDigit() } >= 10) {
            normalizePhoneForWhatsApp(directDigits)
        } else {
            val hasContactsPerm = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasContactsPerm) {
                val msg = "सर, कॉन्टैक्ट्स खोजने के लिए Contacts permission दें।"
                return ActionResult(
                    statusBadge = "NO_CONTACTS_PERM",
                    displayText = msg,
                    speechText = msg
                )
            }
            lookupContactPhone(recipientName)
        }

        if (resolvedPhone.isNullOrBlank()) {
            val msg = "सर, कॉन्टैक्ट्स में '$recipientName' का नंबर नहीं मिला।"
            return ActionResult(
                statusBadge = "CONTACT_NOT_FOUND",
                displayText = msg,
                speechText = msg
            )
        }

        val encodedMsg = URLEncoder.encode(messageText, "UTF-8")
        val waUri = Uri.parse("https://api.whatsapp.com/send?phone=$resolvedPhone&text=$encodedMsg")

        val pm = context.packageManager
        val targetPkg = when {
            isPackageInstalled(pm, "com.whatsapp") -> "com.whatsapp"
            isPackageInstalled(pm, "com.whatsapp.w4b") -> "com.whatsapp.w4b"
            else -> null
        }

        val intent = Intent(Intent.ACTION_VIEW, waUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (targetPkg != null) setPackage(targetPkg)
        }

        return try {
            context.startActivity(intent)
            ActionResult(
                statusBadge = "WA_CONFIRM_WAIT",
                displayText = "WhatsApp opened for $recipientName.\nMessage: \"$messageText\"\n[Waiting for voice confirmation: हाँ / ना]",
                speechText = "",
                handsOffToExternalApp = true,
                suppressLocalSpeech = true,
                pendingWhatsApp = PendingWhatsAppConfirmation(
                    recipientName = recipientName,
                    messageText = messageText,
                    phoneDigits = resolvedPhone
                )
            )
        } catch (_: Exception) {
            val msg = "सर, इस फ़ोन पर WhatsApp नहीं मिला या खुल नहीं सका।"
            ActionResult(
                statusBadge = "WA_OPEN_ERROR",
                displayText = msg,
                speechText = msg
            )
        }
    }

    private fun lookupContactPhone(queryName: String): String? {
        val target = queryName.trim().lowercase()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )

        var exactMatch: String? = null
        var prefixMatch: String? = null
        var containsMatch: String? = null

        return try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val num = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                    if (name.isBlank() || num.isBlank()) continue
                    val lowerName = name.lowercase()
                    when {
                        lowerName == target && exactMatch == null -> exactMatch = num
                        lowerName.startsWith(target) && prefixMatch == null -> prefixMatch = num
                        lowerName.contains(target) && containsMatch == null -> containsMatch = num
                    }
                    if (exactMatch != null) break
                }
            }
            val chosen = exactMatch ?: prefixMatch ?: containsMatch ?: return null
            normalizePhoneForWhatsApp(chosen)
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizePhoneForWhatsApp(raw: String): String {
        var digits = raw.replace(Regex("[^0-9]"), "")
        // Strip leading 0s (e.g., 09876543210 -> 9876543210)
        while (digits.startsWith("0") && digits.length > 10) {
            digits = digits.removePrefix("0")
        }
        // Default 10-digit Indian mobile numbers to country code 91
        if (digits.length == 10) {
            digits = "91$digits"
        }
        return digits
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return try {
            pm.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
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
