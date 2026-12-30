package com.jarvis.assistant.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * AccessibilityService providing:
 * 1) Closing/exiting the foreground app via GLOBAL_ACTION_HOME
 * 2) Clicking WhatsApp's Send button ONLY after explicit user voice confirmation
 */
class JarvisAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand actions only; no passive screen scraping
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    /**
     * Exits/closes the current foreground app by pressing Home.
     */
    fun closeForegroundApp(): Boolean {
        return try {
            performGlobalAction(GLOBAL_ACTION_HOME)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Searches the active WhatsApp window for the Send button (`com.whatsapp:id/send`,
     * `com.whatsapp.w4b:id/send`, or contentDescription "Send" / "भेजें") and clicks it.
     * MUST only be invoked after explicit user voice confirmation.
     */
    fun clickWhatsAppSendButton(): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            // 1) Direct viewId lookups (WhatsApp & WhatsApp Business)
            for (viewId in WHATSAPP_SEND_IDS) {
                val matches = root.findAccessibilityNodeInfosByViewId(viewId)
                if (!matches.isNullOrEmpty()) {
                    for (node in matches) {
                        if (clickNodeOrParent(node)) {
                            return true
                        }
                    }
                }
            }

            // 2) Fallback: recursive scan for contentDescription "Send" / "भेजें"
            return findAndClickByDescription(root)
        } catch (_: Exception) {
            return false
        }
    }

    private fun findAndClickByDescription(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
        val isSendDesc = desc == "send" || desc == "भेजें" || desc == "send message"
        if (isSendDesc && clickNodeOrParent(node)) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (findAndClickByDescription(child)) {
                return true
            }
        }
        return false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 4) {
            if (current.isClickable && current.isEnabled) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            hops++
        }
        return false
    }

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        val isEnabled: Boolean
            get() = instance != null

        private val WHATSAPP_SEND_IDS = listOf(
            "com.whatsapp:id/send",
            "com.whatsapp.w4b:id/send"
        )
    }
}
