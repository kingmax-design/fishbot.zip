package com.fishbot.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Display
import java.util.concurrent.Executors

/** Numbers you can tweak. Everything is a fraction of the screen so it works on any phone. */
object Tune {
    const val HOLD_X = 0.25f          // where the finger presses (fraction of screen width)
    const val HOLD_Y = 0.45f          // (fraction of screen height)
    const val X_LEFT = 0.320f         // reel track: left edge (inside the outline)
    const val X_RIGHT = 0.680f        // reel track: right edge (inside the outline)
    val ROWS = floatArrayOf(0.826f, 0.828f, 0.830f, 0.832f, 0.834f) // rows inside the track
    const val DEADBAND = 0.06f        // bigger = calmer, smaller = twitchier
    const val LEAD_SEC = 0.18f        // look-ahead for the moving bar
    const val STALE_MS = 400          // if the bar or fish flickers away, keep using where it was this long
    const val GONE_MS = 500           // reel really over: let go after this long without bar+fish
    const val MIN_DWELL_MS = 60       // shortest time between switching hold/release (stops rapid tapping)

    // ---- automatic cast and shake
    const val AUTO_SHAKE = true       // tap the SHAKE button for you
    const val AUTO_CAST = true        // cast the rod for you
    const val ROD_X = 0.816f          // the cast (rod) button, bottom right (fraction of width)
    const val ROD_Y = 0.707f          // (fraction of height)
    const val CAST_HOLD_MS = 1600L    // how long to hold the cast button (bigger = stronger cast)
    const val START_DELAY_MS = 5000L  // wait this long after START before the first cast
    const val AFTER_CATCH_MS = 3000L  // wait this long after a catch before casting again
    const val LURE_TIMEOUT_MS = 45000L // no SHAKE or reel for this long: cast again
    const val SCAN_MS = 90L           // how often to look for the SHAKE button
    const val SHAKE_STABLE_MS = 80L   // button must sit still this long before it is tapped
    const val SHAKE_GAP_MS = 250L     // shortest time between two SHAKE taps
}

class CaptureService : Service() {

    companion object {
        const val ACTION_START = "fishbot.START"
        const val ACTION_STOP = "fishbot.STOP"
        @Volatile var running = false
    }

    private class Look(val barL: Float, val barR: Float, val fish: Float)

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    @Volatile private var reader: ImageReader? = null
    private var worker: Thread? = null
    private var debug = false
    private var realW = 0
    private var realH = 0
    private var dpi = 320
    private var stopped = false
    private val saver = Executors.newSingleThreadExecutor()
    private val ring = java.util.ArrayDeque<ByteArray>()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> shutdown()
            ACTION_START -> {
                goForeground()
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>("data")
                if (data == null) { shutdown(); return START_NOT_STICKY }
                if (!running) {
                    debug = intent.getBooleanExtra("debug", false)
                    begin(intent.getIntExtra("code", 0), data)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("fishbot", "FishBot", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptureService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val act = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "STOP", stop
        ).build()
        val n = Notification.Builder(this, "fishbot")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("FishBot is running")
            .setContentText("Pull down and tap STOP to stop")
            .addAction(act)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    @Suppress("DEPRECATION")
    private fun readSize(): Boolean {
        val dm = DisplayMetrics()
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        val changed = dm.widthPixels != realW || dm.heightPixels != realH
        realW = dm.widthPixels; realH = dm.heightPixels; dpi = dm.densityDpi
        return changed
    }

    private fun begin(code: Int, data: Intent) {
        try {
            stopped = false
            val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { shutdown() }
            }, Handler(Looper.getMainLooper()))
            readSize()
            val cw = realW / 2
            val ch = realH / 2
            val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
            reader = r
            vd = mp.createVirtualDisplay(
                "fishbot", cw, ch, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
            )
            running = true
            worker = Thread { loop() }.also { it.start() }
        } catch (e: Exception) {
            shutdown()
        }
    }

    private fun checkSize() {
        if (!readSize()) return
        val cw = realW / 2
        val ch = realH / 2
        val nr = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
        vd?.resize(cw, ch, dpi)
        vd?.surface = nr.surface
        val old = reader
        reader = nr
        old?.close()
    }

    private fun loop() {
        var holding = false
        var prev = -1f
        var prevT = 0L
        var vel = 0f
        var lastCheck = 0L
        var lastShot = 0L
        var lastL = -1f
        var lastR = -1f
        var lastBarT = 0L
        var lastFish = -1f
        var lastFishT = 0L
        var lastSeen = 0L
        var lastFlip = 0L
        // automatic cast / shake
        var wasReeling = false
        var phase = 0                 // 0 = idle, 1 = casting, 2 = waiting for the bite
        var nextCastAt = SystemClock.uptimeMillis() + Tune.START_DELAY_MS
        var castEndAt = 0L
        var luringSince = 0L
        var lastScan = 0L
        var lastShakeSeen = 0L
        var lastTapT = 0L
        var pendX = -1
        var pendY = -1
        var pendT = 0L
        var shakeX = -1
        var shakeY = -1
        while (running) {
            try {
                val now = SystemClock.uptimeMillis()
                if (now - lastCheck > 1000) { lastCheck = now; checkSize() }
                val img = reader?.acquireLatestImage()
                if (img == null) { Thread.sleep(4); continue }
                try {
                    val look = analyze(img)
                    var bl = look.barL
                    var br = look.barR
                    var fx = look.fish
                    // remember what we saw; if the bar or fish flickers away for a moment, use where it was
                    if (bl >= 0) {
                        lastL = bl; lastR = br; lastBarT = now
                    } else if (lastL >= 0 && now - lastBarT < Tune.STALE_MS) {
                        bl = lastL; br = lastR
                    }
                    if (fx >= 0) {
                        lastFish = fx; lastFishT = now
                    } else if (lastFish >= 0 && now - lastFishT < Tune.STALE_MS) {
                        fx = lastFish
                    }
                    var note: String
                    if (bl >= 0 && fx >= 0) {
                        lastSeen = now
                        val c = (bl + br) / 2f
                        val half = (br - bl) / 2f
                        val dt = (now - prevT) / 1000f
                        if (prev >= 0 && dt > 0.005f && dt < 0.3f) vel = 0.6f * vel + 0.4f * (c - prev) / dt
                        prev = c
                        prevT = now
                        val err = fx - (c + vel * Tune.LEAD_SEC)
                        val dead = half * Tune.DEADBAND
                        var want = holding
                        if (err > dead) want = true else if (err < -dead) want = false
                        if (want != holding && (now - lastFlip >= Tune.MIN_DWELL_MS || Math.abs(err) > half)) {
                            holding = want
                            lastFlip = now
                            TapService.instance?.setHold(want, realW * Tune.HOLD_X, realH * Tune.HOLD_Y)
                        }
                        note = "REEL " + (if (holding) "HOLD" else "RELEASE") + " err=" + err.toInt() +
                            " bar=" + bl.toInt() + "-" + br.toInt() + " fish=" + fx.toInt()
                    } else {
                        note = "no reel"
                        if (now - lastSeen > Tune.GONE_MS) {
                            prev = -1f
                            vel = 0f
                            lastL = -1f
                            lastFish = -1f
                            if (holding) {
                                holding = false
                                TapService.instance?.setHold(false, 0f, 0f)
                            }
                        }
                    }

                    // ---------- cast and shake (only when the reel is not running)
                    val reelLive = lastSeen > 0L && now - lastSeen <= Tune.GONE_MS
                    if (reelLive) {
                        wasReeling = true
                        phase = 2
                        pendX = -1
                        shakeX = -1
                    } else {
                        if (wasReeling) {                 // the reel just ended: wait for the catch screen, then cast again
                            wasReeling = false
                            phase = 0
                            nextCastAt = now + Tune.AFTER_CATCH_MS
                        }
                        val tap = TapService.instance
                        if (Tune.AUTO_SHAKE && tap != null && phase != 1 && now - lastScan >= Tune.SCAN_MS) {
                            lastScan = now
                            val sh = findShake(img)
                            if (sh != null) {
                                lastShakeSeen = now
                                shakeX = sh[0]
                                shakeY = sh[1]
                                if (phase == 0) { phase = 2; luringSince = now }
                                val same = pendX >= 0 && Math.abs(sh[0] - pendX) <= 6 && Math.abs(sh[1] - pendY) <= 6
                                if (same) {
                                    if (now - pendT >= Tune.SHAKE_STABLE_MS && now - lastTapT >= Tune.SHAKE_GAP_MS) {
                                        tap.tap(sh[0] * realW / img.width.toFloat(), sh[1] * realH / img.height.toFloat())
                                        lastTapT = now
                                        pendX = -1
                                    }
                                } else {
                                    pendX = sh[0]; pendY = sh[1]; pendT = now
                                }
                            } else {
                                pendX = -1
                                shakeX = -1
                            }
                        }
                        if (Tune.AUTO_CAST && tap != null) {
                            if (phase == 0 && now >= nextCastAt && now - lastShakeSeen > 1500) {
                                tap.castHold(realW * Tune.ROD_X, realH * Tune.ROD_Y, Tune.CAST_HOLD_MS)
                                phase = 1
                                castEndAt = now + Tune.CAST_HOLD_MS + 700
                            } else if (phase == 1 && now >= castEndAt) {
                                phase = 2
                                luringSince = now
                            } else if (phase == 2 && now - luringSince > Tune.LURE_TIMEOUT_MS && now - lastShakeSeen > 8000) {
                                phase = 0
                                nextCastAt = now
                            }
                        }
                    }

                    if (debug && now - lastShot >= 400) {
                        lastShot = now
                        val ph = if (phase == 0) "IDLE" else if (phase == 1) "CASTING" else "WAIT/LURE"
                        snap(img, look, ph + " | " + note + " | shakes=" + TapService.taps + " casts=" + TapService.casts, shakeX, shakeY)
                    }
                } finally {
                    img.close()
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                // keep going
            }
        }
        TapService.instance?.setHold(false, 0f, 0f)
    }

    // ---------------------------------------------------------------- SHAKE button finder

    private val cos12 = FloatArray(12) { Math.cos(2 * Math.PI * it / 12).toFloat() }
    private val sin12 = FloatArray(12) { Math.sin(2 * Math.PI * it / 12).toFloat() }
    private val cos36 = FloatArray(36) { Math.cos(2 * Math.PI * it / 36).toFloat() }
    private val sin36 = FloatArray(36) { Math.sin(2 * Math.PI * it / 36).toFloat() }

    private fun lum(buf: java.nio.ByteBuffer, rs: Int, px: Int, x: Int, y: Int): Int {
        val o = y * rs + x * px
        return maxOf(buf.get(o).toInt() and 0xFF, buf.get(o + 1).toInt() and 0xFF, buf.get(o + 2).toInt() and 0xFF)
    }

    /** Quick test: is there a thin bright ring about 46 px around (cx, cy)? (12 directions) */
    private fun coarse(buf: java.nio.ByteBuffer, rs: Int, px: Int, cx: Int, cy: Int): Boolean {
        var good = 0
        var bad = 0
        for (k in 0 until 12) {
            val c = cos12[k]
            val s = sin12[k]
            var ring = 0
            for (r in 43..49) {
                val v = lum(buf, rs, px, cx + Math.round(r * c), cy + Math.round(r * s))
                if (v > ring) ring = v
            }
            val inner = lum(buf, rs, px, cx + Math.round(36 * c), cy + Math.round(36 * s))
            if (ring - inner >= 40 && ring >= 60) good++ else { bad++; if (bad > 3) return false }
        }
        return good >= 9
    }

    /** Careful test: how many of 36 directions show the ring? */
    private fun fine(buf: java.nio.ByteBuffer, rs: Int, px: Int, cx: Int, cy: Int): Int {
        var good = 0
        for (k in 0 until 36) {
            val c = cos36[k]
            val s = sin36[k]
            var ring = 0
            for (r in 45..47) {
                val v = lum(buf, rs, px, cx + Math.round(r * c), cy + Math.round(r * s))
                if (v > ring) ring = v
            }
            val inner = lum(buf, rs, px, cx + Math.round(38 * c), cy + Math.round(38 * s))
            if (ring - inner >= 40 && ring >= 60) good++
        }
        return good
    }

    /** Finds the round SHAKE button (thin white ring + the word SHAKE). Returns its centre, or null. */
    private fun findShake(img: Image): IntArray? {
        val pl = img.planes[0]
        val buf = pl.buffer
        val rs = pl.rowStride
        val px = pl.pixelStride
        val w = img.width
        val h = img.height
        val m = 49
        var bestGood = 0
        var bestX = -1
        var bestY = -1
        var tries = 0
        var cy = m
        while (cy < h - m) {
            var cx = m
            while (cx < w - m) {
                if (coarse(buf, rs, px, cx, cy)) {
                    tries++
                    if (tries <= 60) {
                        for (dy in -4..4) {
                            for (dx in -4..4) {
                                val x2 = cx + dx
                                val y2 = cy + dy
                                if (x2 < 48 || y2 < 48 || x2 >= w - 48 || y2 >= h - 48) continue
                                val g = fine(buf, rs, px, x2, y2)
                                if (g > bestGood) { bestGood = g; bestX = x2; bestY = y2 }
                            }
                        }
                    }
                }
                cx += 3
            }
            cy += 3
        }
        if (bestGood < 25 || bestY < 62) return null
        // ignore the rod button and the jump button (they are round too)
        if (Math.abs(bestX - (w * 0.816f).toInt()) <= 22 && Math.abs(bestY - (h * 0.7056f).toInt()) <= 22) return null
        if (Math.abs(bestX - (w * 0.8752f).toInt()) <= 26 && Math.abs(bestY - (h * 0.8444f).toInt()) <= 26) return null
        // the word SHAKE gives a typical amount of white in the middle
        var bright = 0
        for (yy in bestY - 13..bestY + 13) {
            for (xx in bestX - 36..bestX + 36) {
                if (lum(buf, rs, px, xx, yy) >= 150) bright++
            }
        }
        if (bright < 110 || bright > 300) return null
        return intArrayOf(bestX, bestY)
    }

    /** Finds the bar (white, or red/brown when the fish is outside it) and the blue-grey fish line. */
    private fun analyze(img: Image): Look {
        val pl = img.planes[0]
        val buf = pl.buffer
        val rs = pl.rowStride
        val px = pl.pixelStride
        val w = img.width
        val h = img.height
        val x0 = (w * Tune.X_LEFT).toInt()
        val n = (w * Tune.X_RIGHT).toInt() - x0
        val barCol = BooleanArray(n)
        val lineCol = BooleanArray(n)
        val darkCol = BooleanArray(n)
        for (i in 0 until n) {
            var b = 0
            var l = 0
            var d = 0
            for (yf in Tune.ROWS) {
                val o = (h * yf).toInt() * rs + (x0 + i) * px
                val r = buf.get(o).toInt() and 0xFF
                val g = buf.get(o + 1).toInt() and 0xFF
                val blu = buf.get(o + 2).toInt() and 0xFF
                val mx = maxOf(r, g, blu)
                val mn = minOf(r, g, blu)
                if (blu >= r + 10 && blu > 40) l++                                          // blue-grey fish line
                else if (mn > 190 || (r >= g + 6 && r >= blu + 12 && r >= 50)) b++          // white bar, or red/brown bar
                if (mx < 60 && mx - mn <= 14) d++                                           // empty dark track
            }
            barCol[i] = b >= 3
            lineCol[i] = l >= 3
            darkCol[i] = d == Tune.ROWS.size
        }
        var dark = 0
        for (v in darkCol) if (v) dark++

        // close tiny gaps in the line
        var last = -99
        for (i in 0 until n) if (lineCol[i]) {
            if (i - last in 2..7) for (j in last + 1 until i) lineCol[j] = true
            last = i
        }
        var bs = -1
        var bn = 0
        var i = 0
        while (i < n) {
            if (lineCol[i]) {
                var j = i
                while (j < n && lineCol[j]) j++
                if (j - i > bn) { bn = j - i; bs = i }
                i = j
            } else i++
        }
        val lineOk = bn >= 2 && bn <= n * 0.06f

        // do not let the fish line count as part of the bar
        if (lineOk) for (k in maxOf(0, bs - 3) until minOf(n, bs + bn + 3)) barCol[k] = false

        // the bar = the widest group of bar columns (small gaps for arrows are allowed)
        var cs = -1
        var ce = -1
        var bestS = -1
        var bestE = -2
        for (k in 0 until n) if (barCol[k]) {
            if (cs < 0) cs = k
            else if (k - ce > 30) {
                if (ce - cs > bestE - bestS) { bestS = cs; bestE = ce }
                cs = k
            }
            ce = k
        }
        if (cs >= 0 && ce - cs > bestE - bestS) { bestS = cs; bestE = ce }
        val barOk = bestS >= 0 && (bestE - bestS) > n * 0.08f && (bestE - bestS) < n * 0.7f && dark >= n * 0.12f

        return Look(
            if (barOk) (x0 + bestS).toFloat() else -1f,
            if (barOk) (x0 + bestE).toFloat() else -1f,
            if (lineOk) x0 + bs + (bn - 1) / 2f else -1f
        )
    }

    /** Draws what the app sees on a picture and keeps the last ~10 seconds of them in memory. */
    private fun snap(img: Image, look: Look, note: String, sx: Int, sy: Int) {
        val pl = img.planes[0]
        val w = img.width
        val h = img.height
        val full = Bitmap.createBitmap(pl.rowStride / pl.pixelStride, h, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(pl.buffer)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawBitmap(full, 0f, 0f, null)
        full.recycle()
        val p = Paint()
        p.strokeWidth = 2f
        p.style = Paint.Style.STROKE
        p.color = Color.WHITE
        c.drawLine(w * Tune.X_LEFT, h * 0.80f, w * Tune.X_LEFT, h * 0.86f, p)
        c.drawLine(w * Tune.X_RIGHT, h * 0.80f, w * Tune.X_RIGHT, h * 0.86f, p)
        p.color = Color.GREEN
        if (look.barL >= 0) {
            c.drawLine(look.barL, h * 0.78f, look.barL, h * 0.88f, p)
            c.drawLine(look.barR, h * 0.78f, look.barR, h * 0.88f, p)
        }
        p.color = Color.MAGENTA
        if (look.fish >= 0) c.drawLine(look.fish, h * 0.76f, look.fish, h * 0.90f, p)
        p.color = Color.CYAN
        if (sx >= 0) c.drawCircle(sx.toFloat(), sy.toFloat(), 46f, p)
        p.style = Paint.Style.FILL
        p.textSize = 17f
        p.color = Color.YELLOW
        c.drawText(note, 10f, 24f, p)
        saver.execute {
            try {
                val out = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                synchronized(ring) {
                    ring.addLast(out.toByteArray())
                    while (ring.size > 24) ring.removeFirst()
                }
            } catch (e: Exception) {
            }
            bmp.recycle()
        }
    }

    /** Saves the kept pictures into Pictures/FishBot (done when you press STOP). */
    private fun dumpPictures() {
        saver.execute {
            val list: List<ByteArray> = synchronized(ring) { ArrayList(ring) }
            val stamp = System.currentTimeMillis()
            var n = 0
            for (bytes in list) {
                try {
                    val v = ContentValues()
                    v.put(MediaStore.Images.Media.DISPLAY_NAME, "fishbot_" + stamp + "_" + (100 + n) + ".jpg")
                    v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FishBot")
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
                    if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                } catch (e: Exception) {
                }
                n++
            }
            synchronized(ring) { ring.clear() }
        }
    }

    private fun shutdown() {
        if (stopped) { stopSelf(); return }
        stopped = true
        running = false
        try { worker?.join(500) } catch (e: Exception) {}
        TapService.instance?.setHold(false, 0f, 0f)
        if (debug) dumpPictures()
        try { vd?.release() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        try { projection?.stop() } catch (e: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        saver.shutdown()
        super.onDestroy()
    }
}
