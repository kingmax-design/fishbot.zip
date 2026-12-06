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
        // automatic shake taps and casts (shown on the debug pictures)
        @Volatile var taps = 0
        @Volatile var casts = 0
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

    /** One quick tap (used for the SHAKE button). Never while the reel is being held. */
    fun tap(px: Float, py: Float) {
        handler.post {
            if (wantHold) return@post
            taps++
            val path = Path().apply { moveTo(px, py) }
            send(GestureDescription.StrokeDescription(path, 0, 45, false), false)
        }
    }

    /** One long press that ends by itself (used for casting). No extra tap at the end. */
    fun castHold(px: Float, py: Float, ms: Long) {
        handler.post { doCast(px, py, ms, 0) }
    }

    // NEW: if Android refuses the cast gesture, try again (up to 3 times) instead of silently losing the cast
    private fun doCast(px: Float, py: Float, ms: Long, attempt: Int) {
        if (wantHold) return
        val path = Path().apply {
            moveTo(px, py)
            lineTo(px + 1f, py)
        }
        val ok = send(GestureDescription.StrokeDescription(path, 0, ms, false), false)
        if (ok) {
            casts++
        } else if (attempt < 3) {
            handler.postDelayed({ doCast(px, py, ms, attempt + 1) }, 250)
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

    private fun send(s: GestureDescription.StrokeDescription, isPress: Boolean): Boolean {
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
        return ok
    }
}
