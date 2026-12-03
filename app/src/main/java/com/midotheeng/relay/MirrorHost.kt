package com.midotheeng.relay

import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/** Invisible screen that shows Android's "Start recording or casting?" question on the phone. */
class MirrorConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (MirrorService.active) { finish(); return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            // Whole screen only: skips the "share one app" option.
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else mpm.createScreenCaptureIntent()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, 1)
        } catch (e: Exception) {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && data != null) {
            ContextCompat.startForegroundService(
                this, Intent(this, MirrorService::class.java).putExtra("code", resultCode).putExtra("data", data)
            )
        }
        try { getSystemService(NotificationManager::class.java).cancel(MirrorService.ASK_ID) } catch (_: Exception) {}
        finish()
    }
}

/**
 * Shows this device's screen on another of your devices, and lets that device control it.
 * Runs only while someone is watching; stops the moment the viewer closes.
 */
class MirrorService : Service() {
    companion object {
        private const val TAG = "RelayMirror"
        private const val NOTIF_ID = 40
        const val ASK_ID = 41
        private const val ACTION_STOP = "com.midotheeng.relay.MIRROR_STOP"
        private const val MAX_SIDE = 1280

        @Volatile var active = false
            private set

        /** Puts the screen brightness back if a previous session didn't get the chance to. */
        fun restoreBrightness(ctx: Context) {
            val p = Prefs(ctx)
            if (p.savedBrightness < 0) return
            try {
                if (Settings.System.canWrite(ctx)) {
                    val cr = ctx.contentResolver
                    if (p.savedBrightnessMode >= 0) Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, p.savedBrightnessMode)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, p.savedBrightness)
                }
            } catch (_: Exception) {}
            p.savedBrightness = -1
            p.savedBrightnessMode = -1
        }

        /** Asks the user on this device whether another device may see the screen. */
        fun ask(ctx: Context, from: String) {
            if (active) return
            val i = Intent(ctx, MirrorConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // A notification as well, in case Android doesn't let the question pop up by itself.
            val pi = PendingIntent.getActivity(ctx, ASK_ID, i, PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(ctx, RelayApp.CH_MIRROR)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("$from wants to show this screen")
                .setContentText("Tap, then choose Start")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            try { ctx.getSystemService(NotificationManager::class.java).notify(ASK_ID, n) } catch (_: Exception) {}
            try { ctx.startActivity(i) } catch (e: Exception) { Log.d(TAG, "consent popup blocked: ${e.message}") }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    @Volatile private var codec: MediaCodec? = null
    private var server: ServerSocket? = null
    @Volatile private var chan: Mirror.Channel? = null
    @Volatile private var running = false
    private var w = 0
    private var h = 0
    private var wake: PowerManager.WakeLock? = null

    /**
     * Android can't show or control a screen that is fully off, so while shared the phone stays awake
     * but at its lowest brightness (nearly black on OLED, very little power). Restored when sharing stops.
     */
    private fun dimPhone(ch: Mirror.Channel) {
        try {
            @Suppress("DEPRECATION")
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "relay:mirror")
                .apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
        } catch (e: Exception) {
            Log.w(TAG, "wakelock", e)
        }
        val p = Prefs(this)
        if (!p.dimWhileShared) return
        if (!Settings.System.canWrite(this)) {
            try {
                ch.send(Mirror.T_INFO, JSONObject().put(
                    "msg", "Tip: on the phone, open Relay → Settings → “Allow changing brightness” so it can go dark while shown here."
                ).toString().toByteArray())
            } catch (_: Exception) {}
            return
        }
        try {
            val cr = contentResolver
            if (p.savedBrightness < 0) {
                p.savedBrightnessMode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, -1)
                p.savedBrightness = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1)
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 1)
        } catch (e: Exception) {
            Log.w(TAG, "dim", e)
        }
    }

    private fun undim() {
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wake = null
        restoreBrightness(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, MirrorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, RelayApp.CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Showing this screen")
            .setContentText("Your other device can see and control this screen.")
            .setOngoing(true)
            .addAction(0, "Stop", stopPi)
            .build()
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, n,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            )
        } catch (e: Exception) {
            Log.w(TAG, "startForeground", e); stopAll(); return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = intent?.let { IntentCompat.getParcelableExtra(it, "data", Intent::class.java) }
        if (data == null) { stopAll(); return START_NOT_STICKY }
        try {
            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopAll() }
            }, main)
            projection = p
        } catch (e: Exception) {
            Log.w(TAG, "projection", e); stopAll(); return START_NOT_STICKY
        }
        running = true
        active = true
        thread(name = "mirror-serve") { serve() }
        return START_NOT_STICKY
    }

    private fun keys(): Keys = RelayService.instance?.keys() ?: Keys(Prefs(this).spaceKey)

    private fun serve() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(Mirror.PORT))
            ss.soTimeout = 90_000 // nobody came: give up
            server = ss
            while (running) {
                val s = ss.accept()
                val c = try { Mirror.accept(s, keys()) } catch (e: Exception) { null }
                if (c == null) { try { s.close() } catch (_: Exception) {}; continue }
                chan = c
                ss.close() // one viewer per session
                val canControl = ClipWatchService.instance != null
                if (!canControl) {
                    c.send(Mirror.T_INFO, JSONObject().put("msg", "View only: turn on “Relay: send what I copy” in this phone's Accessibility settings to control it.").toString().toByteArray())
                }
                startCapture()
                readControls(c)
                break
            }
        } catch (e: SocketTimeoutException) {
            Log.d(TAG, "no viewer came")
        } catch (e: Exception) {
            if (running) Log.w(TAG, "serve", e)
        }
        main.post { stopAll() }
    }

    private fun readControls(c: Mirror.Channel) {
        try {
            while (running) {
                val type = c.input.readUnsignedByte()
                val len = c.input.readInt()
                if (len < 0 || len > 1_000_000) break
                val data = ByteArray(len)
                c.input.readFully(data)
                when (type) {
                    Mirror.T_CONTROL -> {
                        val j = try { JSONObject(String(data)) } catch (_: Exception) { continue }
                        if (j.optString("t") == "sync") {
                            try {
                                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                            } catch (_: Exception) {}
                        } else {
                            ClipWatchService.instance?.control(j)
                        }
                    }
                    Mirror.T_BYE -> break
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "viewer gone: ${e.message}")
        }
    }

    // ---------- capture + encode ----------

    private fun screenSize(): Triple<Int, Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(dm.widthPixels, dm.heightPixels))
        val ww = ((dm.widthPixels * scale).toInt() / 16) * 16
        val hh = ((dm.heightPixels * scale).toInt() / 16) * 16
        return Triple(ww, hh, dm.densityDpi)
    }

    private fun newEncoder(ww: Int, hh: Int): Pair<MediaCodec, Surface> {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ww, hh).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Keep sending frames when the screen doesn't change, so the viewer never stalls.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = c.createInputSurface()
        c.start()
        return c to surface
    }

    private fun startCapture() {
        val p = projection ?: return
        val ch = chan ?: return
        try {
            val (ww, hh, dpi) = screenSize()
            w = ww; h = hh
            val (c, surface) = newEncoder(ww, hh)
            codec = c
            ch.send(Mirror.T_CONFIG, JSONObject().put("w", ww).put("h", hh).toString().toByteArray())
            display = p.createVirtualDisplay(
                "relay-mirror", ww, hh, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )
            pump(c, ch)
            dimPhone(ch)
        } catch (e: Exception) {
            Log.w(TAG, "capture", e)
            try {
                ch.send(Mirror.T_INFO, JSONObject().put("msg", "The phone couldn't start sharing: ${e.message ?: e.javaClass.simpleName}").toString().toByteArray())
            } catch (_: Exception) {}
            main.post { stopAll() }
        }
    }

    /** Sends encoded video until this encoder is replaced or the session ends. */
    private fun pump(c: MediaCodec, ch: Mirror.Channel) = thread(name = "mirror-encode") {
        val info = MediaCodec.BufferInfo()
        val head = java.nio.ByteBuffer.allocate(9)
        try {
            while (running && codec === c) {
                val idx = c.dequeueOutputBuffer(info, 20_000)
                if (idx < 0) continue
                val buf = c.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset); buf.get(bytes, 0, info.size)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        ch.send(Mirror.T_CODEC, bytes)
                    } else {
                        head.clear()
                        head.put((if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) 1 else 0).toByte())
                        head.putLong(info.presentationTimeUs)
                        ch.send(Mirror.T_FRAME, head.array() + bytes)
                    }
                }
                c.releaseOutputBuffer(idx, false)
            }
        } catch (e: Exception) {
            if (running && codec === c) { Log.d(TAG, "send stopped: ${e.message}"); main.post { stopAll() } }
        }
    }

    /** Phone rotated: new picture size, same session. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        thread(name = "mirror-rotate") { onRotated() }
    }

    @Synchronized
    private fun onRotated() {
        val d = display ?: return
        val ch = chan ?: return
        val (ww, hh, dpi) = screenSize()
        if (ww == w && hh == h) return
        try {
            val old = codec
            val (c, surface) = newEncoder(ww, hh)
            codec = c
            w = ww; h = hh
            ch.send(Mirror.T_CONFIG, JSONObject().put("w", ww).put("h", hh).toString().toByteArray())
            d.resize(ww, hh, dpi)
            d.surface = surface
            pump(c, ch)
            try { old?.stop(); old?.release() } catch (_: Exception) {}
        } catch (e: Exception) {
            Log.w(TAG, "rotate", e)
        }
    }

    private fun stopAll() {
        if (!running && projection == null && codec == null) {
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            stopSelf()
            return
        }
        running = false
        active = false
        undim()
        try { chan?.close() } catch (_: Exception) {}
        chan = null
        try { server?.close() } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}
        display = null
        val c = codec
        codec = null
        try { c?.stop(); c?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        if (running) stopAll()
        super.onDestroy()
    }
}
