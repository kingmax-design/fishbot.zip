package com.fishbot.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/**
 * Presses and holds the screen.
 * HOLD    = one long plain press (4 seconds, renewed if still needed). No "continued" strokes.
 * RELEASE = a new 1 ms tap near the left edge. Android cancels the press in progress when a new
 *           gesture starts, so the finger lifts right away.
 */
class TapService : AccessibilityService() {

    companion object {
        @Volatile var instance: TapService? = null
        // shown on the debug pictures: presses started / renewed after 4 s / released by us / cancelled by Android
        @Volatile var starts = 0
        @Volatile var conts = 0
        @Volatile var lifts = 0
        @Volatile var cancels = 0
        private const val HOLD_MS = 4000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wantHold = false
    private var seq = 0
    private var holdX = 500f
    private var holdY = 500f

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun setHold(hold: Boolean, px: Float, py: Float) {
        handler.post {
            if (hold && !wantHold) {
                wantHold = true
                holdX = px
                holdY = py
                starts++
                press()
            } else if (!hold && wantHold) {
                wantHold = false
                lifts++
                lift()
            }
        }
    }

    private fun press() {
        // a tiny 1 pixel move makes Android treat it as a real long press, not an instant tap
        val path = Path().apply {
            moveTo(holdX, holdY)
            lineTo(holdX + 1f, holdY)
        }
        send(GestureDescription.StrokeDescription(path, 0, HOLD_MS, false), true)
    }

    private fun lift() {
        val path = Path().apply { moveTo(holdX * 0.2f, holdY) }
        send(GestureDescription.StrokeDescription(path, 0, 1, false), false)
    }

    private fun send(s: GestureDescription.StrokeDescription, isPress: Boolean) {
        val id = ++seq
        val g = GestureDescription.Builder().addStroke(s).build()
        val ok = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                if (id == seq && isPress && wantHold) {
                    conts++
                    press()
                }
            }
            override fun onCancelled(d: GestureDescription?) {
                if (id == seq && isPress) {
                    cancels++
                    handler.postDelayed({ if (wantHold && id == seq) press() }, 100)
                }
            }
        }, handler)
        if (!ok && isPress) handler.postDelayed({ if (wantHold && id == seq) press() }, 200)
    }
}
