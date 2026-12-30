package com.jarvis.assistant.data

enum class HudState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    ERROR
}

enum class JarvisAction(val wireName: String) {
    NONE("none"),
    SAVE_NOTE("save_note"),
    READ_NOTES("read_notes"),
    CALL_NUMBER("call_number"),
    OPEN_URL("open_url"),
    OPEN_APP("open_app"),
    CLOSE_APP("close_app"),
    PREPARE_WHATSAPP_MESSAGE("prepare_whatsapp_message");

    companion object {
        fun fromWire(raw: String?): JarvisAction {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return values().firstOrNull { it.wireName == normalized } ?: NONE
        }
    }
}

data class JarvisResponse(
    val reply: String,
    val action: JarvisAction,
    val data: String
)

data class NoteItem(
    val id: Long,
    val text: String,
    val timestamp: Long
)
