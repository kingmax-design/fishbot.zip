package com.fishbot.appimport com.fishbot.app

import android.app.Notification

import android.app.Notification
 android.app.NotificationChannel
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
    const val MIN_DWELL_MS = 60      // shortest time between switching hold/release (stops rapid tapping)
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
                        note = (if (holding) "HOLD" else "RELEASE") + " err=" + err.toInt() +
                            " bar=" + bl.toInt() + "-" + br.toInt() + (if (look.barL >= 0) "" else "(old)") +
                            " fish=" + fx.toInt() + (if (look.fish >= 0) "" else "(old)")
                    } else {
                        note = "no reel. bar=" + (look.barL >= 0) + " fish=" + (look.fish >= 0)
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
                    if (debug && now - lastShot >= 400) {
                        lastShot = now
                        snap(img, look, note + "  taps s/c/l/x=" + TapService.starts + "/" + TapService.conts +
                            "/" + TapService.lifts + "/" + TapService.cancels)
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
    private fun snap(img: Image, look: Look, note: String) {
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
