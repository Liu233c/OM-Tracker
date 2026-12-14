package com.liu233.omtracker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lightweight optional AccessibilityService that maps physical gimbal handle buttons
 * (0x02/0x7C shutter & camera-switch events) to the foreground system camera UI.
 */
class GimbalKeyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: GimbalKeyAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance != null

        private val SHUTTER_IDS = arrayOf("shutter_button", "v9_shutter_button", "btn_shutter", "capture_button")
        private val SHUTTER_DESCS = arrayOf("快门", "开始录像", "停止录像", "shutter")
        private val SWITCH_IDS = arrayOf("camera_picker", "v9_camera_picker", "switch_camera", "camera_switch")
        private val SWITCH_DESCS = arrayOf("前置", "后置", "切换镜头", "切换相机", "翻转镜头", "switch camera")

        fun triggerShutter(screenW: Int, screenH: Int): Boolean {
            val svc = instance ?: return false
            if (svc.clickNodeByIdOrDesc(SHUTTER_IDS, SHUTTER_DESCS)) return true
            // Fallback tap on standard bottom-center camera shutter button
            return svc.dispatchTap(screenW * 0.50f, screenH * 0.858f)
        }

        fun triggerSwitchCamera(screenW: Int, screenH: Int): Boolean {
            val svc = instance ?: return false
            if (svc.clickNodeByIdOrDesc(SWITCH_IDS, SWITCH_DESCS)) return true
            // Fallback tap on standard bottom-right front/rear camera toggle
            return svc.dispatchTap(screenW * 0.835f, screenH * 0.858f)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive: only acts when triggered by physical gimbal BLE button frames
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun clickNodeByIdOrDesc(idKeywords: Array<String>, descKeywords: Array<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        val found = findNode(root, idKeywords, descKeywords) ?: return false
        if (found.isClickable && found.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        val r = Rect()
        found.getBoundsInScreen(r)
        return if (!r.isEmpty) dispatchTap(r.exactCenterX(), r.exactCenterY()) else false
    }

    private fun findNode(
        node: AccessibilityNodeInfo,
        idKeywords: Array<String>,
        descKeywords: Array<String>
    ): AccessibilityNodeInfo? {
        val resId = node.viewIdResourceName?.lowercase() ?: ""
        if (resId.isNotEmpty()) {
            for (kw in idKeywords) {
                if (resId.contains(kw)) return node
            }
        }
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (desc.isNotEmpty()) {
            for (kw in descKeywords) {
                if (desc.contains(kw)) return node
            }
        }
        for (i in 0 until node.childCount) {
            val ch = node.getChild(i) ?: continue
            val hit = findNode(ch, idKeywords, descKeywords)
            if (hit != null) return hit
        }
        return null
    }

    private fun dispatchTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}
