package com.jarvis.assistant.voice

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * Ranks installed Android TTS voices to pick a deep, calm JARVIS-style male voice:
 * - For English: prefers en-GB male voices (e.g. en-gb-x-rjs / gbd / gbg / male)
 * - For Hindi: prefers hi-IN deep male voices (e.g. hi-in-x-hid / hie / male)
 */
object JarvisVoicePicker {

    private val DEVANAGARI_REGEX = Regex("[\\u0900-\\u097F]")

    // Well-known Google TTS Android male voice identifiers
    private val KNOWN_MALE_IDS = listOf(
        "hi-in-x-hid",
        "hi-in-x-hie",
        "en-gb-x-rjs",
        "en-gb-x-gbd",
        "en-gb-x-gbg",
        "en-gb-x-fis",
        "en-in-x-ene",
        "en-in-x-enc",
        "en-us-x-iol",
        "en-us-x-iom",
        "en-us-x-tpd"
    )

    private val KNOWN_FEMALE_IDS = listOf(
        "hi-in-x-hia",
        "hi-in-x-hib",
        "hi-in-x-hic",
        "en-gb-x-gba",
        "en-gb-x-gbb",
        "en-gb-x-gbc",
        "en-us-x-sfg",
        "en-us-x-iob",
        "en-us-x-iog",
        "en-in-x-ena",
        "en-in-x-enb"
    )

    fun hasDevanagari(text: String): Boolean = DEVANAGARI_REGEX.containsMatchIn(text)

    fun isLikelyMale(voice: Voice): Boolean {
        val name = voice.name.lowercase(Locale.ROOT)
        if (KNOWN_MALE_IDS.any { name.contains(it) }) return true
        if (KNOWN_FEMALE_IDS.any { name.contains(it) }) return false
        if (name.contains("female") || name.contains("woman")) return false
        if (name.contains("male") || name.contains("man") || name.contains("george") || name.contains("arthur")) {
            return true
        }
        return false
    }

    fun pickBestVoice(
        tts: TextToSpeech,
        preferredVoiceName: String,
        preferHindi: Boolean
    ): Voice? {
        val voices = runCatching { tts.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        if (voices.isEmpty()) return null

        // 1) Respect explicit user selection in Settings
        if (preferredVoiceName.isNotBlank()) {
            voices.firstOrNull { it.name.equals(preferredVoiceName, ignoreCase = true) }?.let {
                return it
            }
        }

        // 2) Auto-pick the best deep male voice for the target language
        val ranked = voices.sortedByDescending { scoreVoice(it, preferHindi) }
        return ranked.firstOrNull { scoreVoice(it, preferHindi) > 0 } ?: ranked.firstOrNull()
    }

    fun getSortedDisplayVoices(tts: TextToSpeech): List<Voice> {
        val voices = runCatching { tts.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        return voices.sortedWith(
            compareByDescending<Voice> { relevantLangRank(it) }
                .thenByDescending { if (isLikelyMale(it)) 1 else 0 }
                .thenByDescending { it.quality }
                .thenBy { it.locale.toLanguageTag() }
                .thenBy { it.name }
        )
    }

    fun formatVoiceLabel(voice: Voice): String {
        val tag = voice.locale.toLanguageTag().uppercase(Locale.ROOT)
        val badges = mutableListOf(tag)
        if (isLikelyMale(voice)) badges.add("MALE")
        if (voice.isNetworkConnectionRequired) badges.add("NET") else badges.add("LOCAL")
        val shortName = voice.name
            .replace("-network", "")
            .replace("-local", "")
        return "$shortName  [${badges.joinToString(" • ")}]"
    }

    private fun relevantLangRank(voice: Voice): Int {
        val lang = voice.locale.language.lowercase(Locale.ROOT)
        val country = voice.locale.country.uppercase(Locale.ROOT)
        return when {
            lang == "en" && country == "GB" -> 4
            lang == "hi" && country == "IN" -> 3
            lang == "en" && country == "IN" -> 2
            lang == "en" -> 1
            lang == "hi" -> 1
            else -> 0
        }
    }

    private fun scoreVoice(voice: Voice, preferHindi: Boolean): Int {
        val name = voice.name.lowercase(Locale.ROOT)
        val lang = voice.locale.language.lowercase(Locale.ROOT)
        val country = voice.locale.country.uppercase(Locale.ROOT)

        var score = 0

        if (preferHindi) {
            when {
                lang == "hi" && country == "IN" -> score += 100
                lang == "hi" -> score += 80
                lang == "en" && country == "IN" -> score += 30
                lang == "en" && country == "GB" -> score += 20
                else -> score -= 50
            }
            if (name.contains("hi-in-x-hid")) score += 60
            if (name.contains("hi-in-x-hie")) score += 50
        } else {
            when {
                lang == "en" && country == "GB" -> score += 100
                lang == "en" && country == "IN" -> score += 65
                lang == "en" -> score += 50
                lang == "hi" && country == "IN" -> score += 15
                else -> score -= 50
            }
            if (name.contains("en-gb-x-rjs") || name.contains("en-gb-x-gbd") || name.contains("en-gb-x-gbg")) {
                score += 60
            }
        }

        if (isLikelyMale(voice)) score += 40
        if (KNOWN_FEMALE_IDS.any { name.contains(it) } || name.contains("female")) score -= 35
        if (!voice.isNetworkConnectionRequired) score += 8 // Prefer instant local voice when tied
        if (voice.quality >= Voice.QUALITY_HIGH) score += 10

        return score
    }
}
