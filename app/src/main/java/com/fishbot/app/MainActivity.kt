package com.fishbot.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var debugBox: CheckBox

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(48, 32, 48, 32)

        fun text(t: String): TextView {
            val v = TextView(this); v.text = t; v.textSize = 15f; col.addView(v); return v
        }
        fun button(t: String, f: () -> Unit) {
            val v = Button(this); v.text = t; v.setOnClickListener { f() }; col.addView(v)
        }

        text("FishBot step 1: only the REEL part.\nCast and shake yourself. When the reel bar shows up, FishBot keeps the fish line inside the white bar.")
        button("1) App info  (tap the 3 dots > Allow restricted settings)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        button("2) Accessibility settings  (turn FishBot ON)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        debugBox = CheckBox(this)
        debugBox.text = "Save debug pictures (Pictures/FishBot)"
        debugBox.isChecked = true
        col.addView(debugBox)
        button("3) START  (choose 'Entire screen')") { start() }
        button("STOP") {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        }
        status = text("")
        setContentView(ScrollView(this).also { it.addView(col) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    private fun start() {
        if (TapService.instance == null) {
            Toast.makeText(this, "Turn FishBot ON in Accessibility settings first", Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), 42)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 42 && res == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_START)
                .putExtra("code", res).putExtra("data", data).putExtra("debug", debugBox.isChecked)
            startForegroundService(i)
            Toast.makeText(this, "FishBot is running. Open Fisch!", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        status.text = "Accessibility: " + (if (TapService.instance != null) "ON" else "OFF") +
            "\nFishBot: " + (if (CaptureService.running) "RUNNING" else "stopped")
    }
}
