package com.ultrondroid.assistant.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.ultrondroid.assistant.router.SensitiveRedactor
import java.lang.ref.WeakReference

class UltronAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive event observation; screen content is queried on demand
    }

    override fun onInterrupt() {
        // No continuous streams to tear down
    }

    override fun onDestroy() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onDestroy()
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun performNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    fun performTakeScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun findAndClickByText(targetText: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val query = targetText.trim()
        if (query.isEmpty()) return false

        val matches = root.findAccessibilityNodeInfosByText(query)
        for (node in matches) {
            if (clickNodeOrParent(node)) return true
        }
        return clickByContentDescriptionRecursive(root, query)
    }

    private fun clickByContentDescriptionRecursive(node: AccessibilityNodeInfo?, query: String): Boolean {
        if (node == null) return false
        val desc = node.contentDescription?.toString().orEmpty()
        val text = node.text?.toString().orEmpty()
        if (desc.contains(query, ignoreCase = true) || text.contains(query, ignoreCase = true)) {
            if (clickNodeOrParent(node)) return true
        }
        for (i in 0 until node.childCount) {
            if (clickByContentDescriptionRecursive(node.getChild(i), query)) return true
        }
        return false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable && current.isEnabled) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
            depth++
        }
        return false
    }

    fun scrollScreen(scrollDown: Boolean): Boolean {
        val root = rootInActiveWindow
        if (root != null && tryScrollableNode(root, scrollDown)) {
            return true
        }
        return performSwipeScroll(scrollDown)
    }

    private fun tryScrollableNode(node: AccessibilityNodeInfo?, scrollDown: Boolean): Boolean {
        if (node == null) return false
        if (node.isScrollable) {
            val action = if (scrollDown) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (node.performAction(action)) return true
        }
        for (i in 0 until node.childCount) {
            if (tryScrollableNode(node.getChild(i), scrollDown)) return true
        }
        return false
    }

    private fun performSwipeScroll(scrollDown: Boolean): Boolean {
        val displayMetrics = resources.displayMetrics
        val centerX = displayMetrics.widthPixels / 2f
        val startY = if (scrollDown) displayMetrics.heightPixels * 0.72f else displayMetrics.heightPixels * 0.30f
        val endY = if (scrollDown) displayMetrics.heightPixels * 0.28f else displayMetrics.heightPixels * 0.74f

        val path = Path().apply {
            moveTo(centerX, startY)
            lineTo(centerX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 280L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun readCurrentScreenText(maxLength: Int = 500): String {
        val root = rootInActiveWindow ?: return ""
        val builder = StringBuilder()
        collectScreenText(root, builder, maxLength * 2)
        val raw = builder.toString().replace(Regex("\\s+"), " ").trim()
        val redacted = SensitiveRedactor.redact(raw)
        return if (redacted.length > maxLength) {
            redacted.take(maxLength)
        } else {
            redacted
        }
    }

    private fun collectScreenText(node: AccessibilityNodeInfo?, out: StringBuilder, hardCap: Int) {
        if (node == null || out.length >= hardCap) return
        if (!node.isPassword) {
            val txt = node.text?.toString()?.trim()
            if (!txt.isNullOrEmpty()) {
                out.append(txt).append(". ")
            } else {
                val desc = node.contentDescription?.toString()?.trim()
                if (!desc.isNullOrEmpty()) {
                    out.append(desc).append(". ")
                }
            }
        }
        for (i in 0 until node.childCount) {
            collectScreenText(node.getChild(i), out, hardCap)
            if (out.length >= hardCap) break
        }
    }

    fun pasteTextToFocusedField(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return true
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("UltronDroid", text))
        return focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<UltronAccessibilityService>? = null

        fun getInstance(): UltronAccessibilityService? = instanceRef?.get()

        fun isServiceEnabled(): Boolean = instanceRef?.get() != null
    }
}
