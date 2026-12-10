package com.mehebub.remotesupport

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Performs tap / swipe / global actions requested by the paired controller.
 * This only works after the phone owner manually enables this service in
 * Android Settings > Accessibility. Window content access is used ONLY to
 * find the focused text field for controller-sent typing; it never reads,
 * logs or transmits content and does no keylogging.
 */
class RemoteAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not used: this service only injects gestures on request.
    }

    override fun onInterrupt() {
        // Nothing to interrupt.
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** x, y are normalized 0f..1f coordinates. */
    fun tap(x: Float, y: Float) {
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(x.coerceIn(0f, 1f) * metrics.widthPixels, y.coerceIn(0f, 1f) * metrics.heightPixels)
        }
        dispatch(path, 60L)
    }

    /** Coordinates are normalized 0f..1f. */
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(x1.coerceIn(0f, 1f) * metrics.widthPixels, y1.coerceIn(0f, 1f) * metrics.heightPixels)
            lineTo(x2.coerceIn(0f, 1f) * metrics.widthPixels, y2.coerceIn(0f, 1f) * metrics.heightPixels)
        }
        dispatch(path, durationMs.coerceIn(50L, 2000L))
    }

    fun longPress(x: Float, y: Float) {
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(x.coerceIn(0f, 1f) * metrics.widthPixels, y.coerceIn(0f, 1f) * metrics.heightPixels)
        }
        dispatch(path, 650L)
    }

    /** Returns false when Android blocks/does not support the action. */
    fun globalAction(name: String): Boolean {
        val action = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            // Lock screen needs API 28+; older devices simply ignore it.
            "lock" -> if (android.os.Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return false
            else -> return false
        }
        return try { performGlobalAction(action) } catch (e: Exception) { false }
    }

    /**
     * Type [text] into the focused editable field: ACTION_SET_TEXT first,
     * then ACTION_PASTE (caller puts text on clipboard first). True only
     * if Android accepted one; caller then falls back honestly.
     */
    fun typeText(text: String): Boolean {
        if (text.isEmpty()) return false
        var node: AccessibilityNodeInfo? = null
        return try {
            val root = rootInActiveWindow ?: return false
            node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            if (!node.isEditable) return false
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
                )
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) true
            else node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            false
        } finally {
            try { node?.recycle() } catch (e: Exception) { /* ignore */ }
        }
    }


    private fun dispatch(path: Path, durationMs: Long) {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }

    companion object {
        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }
}
