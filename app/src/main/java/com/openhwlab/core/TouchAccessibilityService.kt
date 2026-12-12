package com.openhwlab.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent

/**
 * The only non-root way to see the digitizer and the hardware buttons system-wide.
 *
 * This service is deliberately passive:
 *  - key events are observed and returned as false, so volume/power/media keep working;
 *  - motion events arrive only while the user has asked for raw capture (`touch on`) and
 *    the capture window is running, and they are likewise never consumed here.
 *
 * Nothing is written to storage and no window is drawn. If the user turns the service off
 * in Settings the daemon simply reports that touch is unavailable.
 */
class TouchAccessibilityService : AccessibilityService() {

    private val ui = Handler(Looper.getMainLooper())
    private val expiryTick = object : Runnable {
        override fun run() {
            TouchBridge.expireCaptureIfDue()
            if (TouchBridge.captureLeftMs() > 0) ui.postDelayed(this, 500)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            val info = serviceInfo ?: AccessibilityServiceInfo()
            // Watch buttons without swallowing them, and let the daemon flip motion capture
            // on and off later through setServiceInfo.
            info.flags = (info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS)
                .and(AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv())
                .and(AccessibilityServiceInfo.FLAG_SEND_MOTION_EVENTS.inv())
            info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            info.notificationTimeout = 0
            if (Build.VERSION.SDK_INT >= 31) info.setMotionEventSources(0)
            serviceInfo = info
        }.onFailure { OhlLog.i("touch", "service info setup failed: ${it.message}") }
        TouchBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean = TouchBridge.onKey(event)

    override fun onMotionEvent(event: MotionEvent) {
        if (TouchBridge.captureActive()) TouchBridge.onMotion(event)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        TouchBridge.detach(this)
        ui.removeCallbacks(expiryTick)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        TouchBridge.detach(this)
        ui.removeCallbacks(expiryTick)
        super.onDestroy()
    }

    fun scheduleCaptureExpiry() {
        ui.removeCallbacks(expiryTick)
        if (Build.VERSION.SDK_INT >= 31) ui.postDelayed(expiryTick, 1000)
    }
}
