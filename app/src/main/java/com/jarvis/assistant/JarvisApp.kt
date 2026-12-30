package com.jarvis.assistant

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class JarvisApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return

            val wakeChannel = NotificationChannel(
                CHANNEL_WAKE_WORD,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(wakeChannel)

            val triggerChannel = NotificationChannel(
                CHANNEL_WAKE_TRIGGER,
                "JARVIS Wake Trigger",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when the wake word launches JARVIS."
                enableVibration(true)
            }
            nm.createNotificationChannel(triggerChannel)
        }
    }

    companion object {
        const val CHANNEL_WAKE_WORD = "jarvis_wake_word_channel"
        const val CHANNEL_WAKE_TRIGGER = "jarvis_wake_trigger_channel"
    }
}
