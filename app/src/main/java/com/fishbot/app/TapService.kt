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
 * HOLD = one long press, continued in 1 second pieces.
 * RELEASE = a new 1 ms tap near the left edge. Android cancels the press in progress when a new
 * gesture starts, so the finger lifts right away instead of waiting for the piece to end.
 */
class TapService : AccessibilityService() {

    companion object {
        @Volatile var instance: TapService? = null
        private const val CHUNK = 1000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wantHold = false
    private var seq = 0
    private var stroke: GestureDescription.StrokeDescription? = null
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
                press()
            } else if (!hold && wantHold) {
                wantHold = false
                release()
            }
        }
    }

    private fun press() {
        val path = Path().apply { moveTo(holdX, holdY) }
        send(GestureDescription.StrokeDescription(path, 0, CHUNK, true), true)
    }

    private fun release() {
        val path = Path().apply { moveTo(holdX * 0.2f, holdY) }
        send(GestureDescription.StrokeDescription(path, 0, 1, false), false)
    }

    private fun send(s: GestureDescription.StrokeDescription, more: Boolean) {
        val id = ++seq
        stroke = if (more) s else null
        val g = GestureDescription.Builder().addStroke(s).build()
        dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                if (id != seq || !more || !wantHold) return
                val old = stroke ?: return
                val path = Path().apply { moveTo(holdX, holdY) }
                send(old.continueStroke(path, 0, CHUNK, true), true)
            }
            override fun onCancelled(d: GestureDescription?) {
                if (id != seq || !more) return
                stroke = null
                handler.postDelayed({ if (wantHold && id == seq) press() }, 50)
            }
        }, handler)
    }
}
