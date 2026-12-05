package com.fishbot.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/** Presses and holds the screen. Holding is done as a chain of 1 second "continued" strokes. */
class TapService : AccessibilityService() {

    companion object {
        @Volatile var instance: TapService? = null
        // counters shown on the debug pictures: new presses / continues / lifts / cancels
        @Volatile var starts = 0
        @Volatile var conts = 0
        @Volatile var lifts = 0
        @Volatile var cancels = 0
        private const val CHUNK = 1000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wantHold = false
    private var touching = false
    private var inFlight = false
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
            if (hold && !touching && !inFlight) { holdX = px; holdY = py }
            wantHold = hold
            pump()
        }
    }

    private fun pump() {
        if (inFlight) return
        val path = Path().apply { moveTo(holdX, holdY) }
        val old = stroke
        if (wantHold) {
            val s = if (touching && old != null) {
                conts++
                old.continueStroke(path, 0, CHUNK, true)
            } else {
                starts++
                GestureDescription.StrokeDescription(path, 0, CHUNK, true)
            }
            send(s, true)
        } else if (touching && old != null) {
            lifts++
            send(old.continueStroke(path, 0, 10, false), false)
        }
    }

    private fun send(s: GestureDescription.StrokeDescription, more: Boolean) {
        inFlight = true
        stroke = s
        val g = GestureDescription.Builder().addStroke(s).build()
        val ok = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                inFlight = false
                touching = more
                if (!more) stroke = null
                pump()
            }
            override fun onCancelled(d: GestureDescription?) {
                cancels++
                inFlight = false
                touching = false
                stroke = null
                handler.postDelayed({ pump() }, 40)
            }
        }, handler)
        if (!ok) { inFlight = false; touching = false; stroke = null }
    }
}
