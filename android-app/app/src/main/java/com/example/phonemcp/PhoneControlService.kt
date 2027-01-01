package com.example.phonemcp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

class PhoneControlService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PhoneControlService? = null
            private set

        // Add any banking, UPI, password manager, or sensitive apps you want to block
        private val BLOCKED_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.user",
            "com.phonepe.app",
            "net.one97.paytm",
            "com.bitwarden.android",
            "com.onepassword.android"
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Commands are executed on demand via RelayClient
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun executeCommand(action: String, params: JSONObject): JSONObject {
        val currentPkg = rootInActiveWindow?.packageName?.toString()
        if (action != "global_action" && action != "open_app" && currentPkg in BLOCKED_PACKAGES) {
            throw SecurityException("Blocked on sensitive app: $currentPkg")
        }

        return when (action) {
            "get_screen_elements" -> getScreenElements(params.optInt("maxNodes", 80))
            "tap_element" -> tapElement(params)
            "swipe" -> performSwipe(params)
            "type_text" -> typeText(params.getString("text"))
            "global_action" -> performGlobal(params.getString("action"))
            "open_app" -> openApp(params.getString("packageName"))
            else -> throw IllegalArgumentException("Unsupported action: $action")
        }
    }

    private fun getScreenElements(maxNodes: Int): JSONObject {
        val root = rootInActiveWindow ?: throw IllegalStateException("No active window")
        val nodes = JSONArray()
        val rect = Rect()

        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null || nodes.length() >= maxNodes) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val interesting = text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable

            if (interesting && node.isVisibleToUser) {
                node.getBoundsInScreen(rect)
                nodes.put(
                    JSONObject()
                        .put("text", text)
                        .put("contentDescription", desc)
                        .put("className", node.className?.toString().orEmpty())
                        .put("clickable", node.isClickable)
                        .put("editable", node.isEditable)
                        .put("centerX", rect.centerX())
                        .put("centerY", rect.centerY())
                        .put("bounds", listOf(rect.left, rect.top, rect.right, rect.bottom))
                )
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i))
            }
        }

        visit(root)
        return JSONObject()
            .put("packageName", root.packageName?.toString().orEmpty())
            .put("count", nodes.length())
            .put("elements", nodes)
    }

    private fun tapElement(params: JSONObject): JSONObject {
        val targetText = params.optString("text", "").trim()
        if (targetText.isNotEmpty()) {
            val root = rootInActiveWindow ?: throw IllegalStateException("No active window")
            val match = findNodeByText(root, targetText)
                ?: throw IllegalStateException("No visible element matched: $targetText")
            val rect = Rect()
            match.getBoundsInScreen(rect)
            val clicked = match.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked) {
                dispatchTap(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
            return JSONObject()
                .put("tappedText", targetText)
                .put("x", rect.centerX())
                .put("y", rect.centerY())
        }

        if (!params.has("x") || !params.has("y")) {
            throw IllegalArgumentException("Provide either 'text' or both 'x' and 'y'.")
        }
        val x = params.getDouble("x").toFloat()
        val y = params.getDouble("y").toFloat()
        dispatchTap(x, y)
        return JSONObject().put("tappedX", x).put("tappedY", y)
    }

    private fun findNodeByText(node: AccessibilityNodeInfo?, query: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString().orEmpty()
        val d = node.contentDescription?.toString().orEmpty()
        if (node.isVisibleToUser && (t.contains(query, ignoreCase = true) || d.contains(query, ignoreCase = true))) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findNodeByText(node.getChild(i), query)
            if (found != null) return found
        }
        return null
    }

    private fun dispatchTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 60)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun performSwipe(params: JSONObject): JSONObject {
        val startX = params.getDouble("startX").toFloat()
        val startY = params.getDouble("startY").toFloat()
        val endX = params.getDouble("endX").toFloat()
        val endY = params.getDouble("endY").toFloat()
        val duration = params.optLong("durationMs", 300L).coerceIn(50L, 2000L)

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
        return JSONObject().put("swiped", true).put("durationMs", duration)
    }

    private fun typeText(text: String): JSONObject {
        val root = rootInActiveWindow ?: throw IllegalStateException("No active window")
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: throw IllegalStateException("No editable input field is focused or visible.")
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) throw IllegalStateException("Failed to set text on target field.")
        return JSONObject().put("typed", text)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun performGlobal(action: String): JSONObject {
        val code = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> throw IllegalArgumentException("Unknown global action: $action")
        }
        val ok = performGlobalAction(code)
        return JSONObject().put("action", action).put("success", ok)
    }

    private fun openApp(packageName: String): JSONObject {
        if (packageName in BLOCKED_PACKAGES) {
            throw SecurityException("Blocked app package: $packageName")
        }
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: throw IllegalStateException("App not found: $packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return JSONObject().put("launched", packageName)
    }
}
