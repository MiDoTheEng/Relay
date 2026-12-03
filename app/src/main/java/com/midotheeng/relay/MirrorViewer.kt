package com.midotheeng.relay

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlin.math.max

/** Plays the H.264 picture coming from the other device onto a surface. */
private class Decoder(surface: Surface, w: Int, h: Int, csd: ByteArray) {
    private val codec: MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    @Volatile private var alive = true

    init {
        fun format(lowLatency: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            val (sps, pps) = split(csd)
            if (sps != null && pps != null) {
                setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
            if (lowLatency && Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        try {
            codec.configure(format(true), surface, null, 0)
        } catch (e: Exception) {
            codec.reset()
            codec.configure(format(false), surface, null, 0)
        }
        codec.start()
        thread(name = "mirror-decode") { drain() }
    }

    /** Splits the encoder's setup data into its SPS and PPS parts. */
    private fun split(b: ByteArray): Pair<ByteArray?, ByteArray?> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 3 < b.size) {
            if (b[i] == 0.toByte() && b[i + 1] == 0.toByte() && b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte()) { starts += i; i += 4; continue }
            i++
        }
        if (starts.size < 2) return null to null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        starts.forEachIndexed { k, s ->
            val end = if (k + 1 < starts.size) starts[k + 1] else b.size
            val nal = b.copyOfRange(s, end)
            when (nal.getOrNull(4)?.toInt()?.and(0x1f)) {
                7 -> sps = nal
                8 -> pps = nal
            }
        }
        return sps to pps
    }

    fun feed(data: ByteArray, off: Int, len: Int, pts: Long) {
        if (!alive) return
        try {
            val idx = codec.dequeueInputBuffer(20_000)
            if (idx < 0) return
            val b = codec.getInputBuffer(idx) ?: return
            b.clear()
            b.put(data, off, len)
            codec.queueInputBuffer(idx, 0, len, pts, 0)
        } catch (e: Exception) {
            Log.d("RelayMirror", "decode: ${e.message}")
        }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        while (alive) {
            try {
                val idx = codec.dequeueOutputBuffer(info, 20_000)
                if (idx >= 0) codec.releaseOutputBuffer(idx, true)
            } catch (_: Exception) {
                if (!alive) break
            }
        }
    }

    fun release() {
        alive = false
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }
}

/**
 * One live screen-sharing connection to another device. It outlives windows, so the picture
 * can move between the full window and the floating window without reconnecting.
 */
class MirrorSession private constructor(private val app: Context, val peerId: String, val peerName: String) {
    companion object {
        @Volatile var current: MirrorSession? = null
            private set

        /** Returns the running session for this device, or starts a new one. */
        fun open(ctx: Context, peerId: String): MirrorSession? {
            val peer = Peers.state.value[peerId] ?: return null
            current?.let { if (it.peerId == peerId && !it.closed) return it; it.close() }
            return MirrorSession(ctx.applicationContext, peerId, peer.name).also { current = it; it.start() }
        }
    }

    val status = MutableStateFlow("")
    val info = MutableStateFlow<String?>(null)
    val aspect = MutableStateFlow(9f / 19.5f)
    val showing = MutableStateFlow(false)
    /** True once the user closed it. */
    val ended = MutableStateFlow(false)

    @Volatile var closed = false
        private set
    @Volatile private var chan: Mirror.Channel? = null
    @Volatile private var surface: Surface? = null
    @Volatile private var decoder: Decoder? = null
    @Volatile private var csd: ByteArray? = null
    @Volatile private var vw = 0
    @Volatile private var vh = 0
    @Volatile private var generation = 0
    private val sendExec = Executors.newSingleThreadExecutor()

    fun start() {
        showing.value = false
        info.value = null
        status.value = "On your $peerName: tap “Start” to share its screen."
        val gen = ++generation
        try { chan?.close() } catch (_: Exception) {}
        chan = null
        RelayService.requestMirror(app, peerId)
        thread(name = "mirror-connect") { connectLoop(gen) }
    }

    private fun keys(): Keys = RelayService.instance?.keys() ?: Keys(Prefs(app).spaceKey)

    private fun connectLoop(gen: Int) {
        val deadline = System.currentTimeMillis() + 75_000
        while (!closed && gen == generation && System.currentTimeMillis() < deadline) {
            val hosts = Peers.state.value[peerId]?.hosts ?: emptyList()
            for (h in hosts) {
                try {
                    val c = Mirror.connect(h, keys(), 1500)
                    if (closed || gen != generation) { c.close(); return }
                    chan = c
                    status.value = "Connecting…"
                    readLoop(c, gen)
                    return
                } catch (e: WrongSpace) {
                    status.value = "$peerName is linked to other devices."
                    return
                } catch (_: Exception) {
                }
            }
            Thread.sleep(1000)
        }
        if (!closed && gen == generation) {
            status.value = "Couldn't connect. Both devices need to be on the same Wi-Fi, and “Start” must be tapped on the $peerName."
        }
    }

    private fun readLoop(c: Mirror.Channel, gen: Int) {
        try {
            while (!closed && gen == generation) {
                val type = c.input.readUnsignedByte()
                val len = c.input.readInt()
                if (len < 0 || len > 20_000_000) break
                val data = ByteArray(len)
                c.input.readFully(data)
                when (type) {
                    Mirror.T_CONFIG -> {
                        val j = JSONObject(String(data))
                        vw = j.getInt("w"); vh = j.getInt("h")
                        aspect.value = vw.toFloat() / vh
                    }
                    Mirror.T_CODEC -> { csd = data; rebuildDecoder() }
                    Mirror.T_FRAME -> if (len > 9) {
                        val pts = ByteBuffer.wrap(data, 1, 8).long
                        decoder?.feed(data, 9, len - 9, pts)
                        if (!showing.value) showing.value = true
                    }
                    Mirror.T_INFO -> info.value = try { JSONObject(String(data)).optString("msg") } catch (_: Exception) { null }
                }
            }
        } catch (e: Exception) {
            Log.d("RelayMirror", "stream ended: ${e.message}")
        }
        if (!closed && gen == generation) {
            showing.value = false
            status.value = "Disconnected." + (info.value?.let { "\n$it" } ?: "")
        }
    }

    @Synchronized
    private fun rebuildDecoder() {
        decoder?.release()
        decoder = null
        val s = surface ?: return
        val c = csd ?: return
        if (vw == 0 || vh == 0) return
        decoder = try { Decoder(s, vw, vh, c) } catch (e: Exception) { Log.w("RelayMirror", "decoder", e); null }
        // Ask for a full picture right away so the new window isn't blank for a moment.
        control(JSONObject().put("t", "sync"))
    }

    @Synchronized
    fun attach(s: Surface) {
        surface = s
        rebuildDecoder()
    }

    @Synchronized
    fun detach(s: Surface) {
        if (surface !== s) return
        decoder?.release()
        decoder = null
        surface = null
    }

    fun control(j: JSONObject) {
        sendExec.execute {
            try { chan?.send(Mirror.T_CONTROL, j.toString().toByteArray()) } catch (_: Exception) {}
        }
    }

    fun key(k: String) = control(JSONObject().put("t", "key").put("k", k))

    fun close() {
        if (closed) return
        closed = true
        ended.value = true
        val c = chan
        chan = null
        thread {
            try { c?.send(Mirror.T_BYE, ByteArray(0)) } catch (_: Exception) {}
            c?.close()
        }
        synchronized(this) { decoder?.release(); decoder = null }
        sendExec.shutdown()
        if (current === this) current = null
    }
}

/** Turns finger movements on the picture into taps, long presses and swipes on the other device. */
class TouchMapper(private val send: (JSONObject) -> Unit) : View.OnTouchListener {
    private val pts = ArrayList<FloatArray>()
    private var downAt = 0L

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, ev: MotionEvent): Boolean {
        if (v.width == 0 || v.height == 0) return true
        val x = (ev.x / v.width).coerceIn(0f, 1f)
        val y = (ev.y / v.height).coerceIn(0f, 1f)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pts.clear(); pts.add(floatArrayOf(x, y)); downAt = ev.eventTime
            }
            MotionEvent.ACTION_MOVE -> {
                val l = pts.lastOrNull() ?: return true
                if (hypot(x - l[0], y - l[1]) > 0.004f) pts.add(floatArrayOf(x, y))
            }
            MotionEvent.ACTION_UP -> {
                pts.add(floatArrayOf(x, y))
                val dur = ev.eventTime - downAt
                val f = pts.first()
                val moved = pts.any { hypot(it[0] - f[0], it[1] - f[1]) > 0.02f }
                val j = when {
                    !moved && dur < 450 -> JSONObject().put("t", "tap").put("x", f[0].toDouble()).put("y", f[1].toDouble())
                    !moved -> JSONObject().put("t", "long").put("x", f[0].toDouble()).put("y", f[1].toDouble()).put("d", dur)
                    else -> {
                        val step = max(1, pts.size / 30)
                        val arr = JSONArray()
                        pts.forEachIndexed { i, p ->
                            if (i % step == 0 || i == pts.lastIndex) arr.put(JSONArray().put(p[0].toDouble()).put(p[1].toDouble()))
                        }
                        JSONObject().put("t", "swipe").put("p", arr).put("d", dur)
                    }
                }
                send(j)
            }
        }
        return true
    }
}

/** Full window on this device showing another device's screen. */
class MirrorActivity : ComponentActivity() {
    companion object {
        fun open(ctx: Context, peerId: String) {
            ctx.startActivity(
                Intent(ctx, MirrorActivity::class.java).putExtra("peer", peerId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private var session: MirrorSession? = null
    private var handedOff = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val peerId = intent.getStringExtra("peer") ?: run { finish(); return }
        val s = MirrorSession.open(this, peerId) ?: run { finish(); return }
        session = s
        MirrorFloatService.hide(this) // one window at a time
        setContent { RelayTheme { Screen(s) } }
    }

    private fun goFloating() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow Relay to display over other apps, then tap Float again", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {}
            return
        }
        handedOff = true
        MirrorFloatService.show(this)
        finish()
    }

    @Composable
    private fun Screen(s: MirrorSession) {
        var typing by remember { mutableStateOf(false) }
        var text by remember { mutableStateOf("") }
        val st by s.status.collectAsState()
        val inf by s.info.collectAsState()
        val ratio by s.aspect.collectAsState()
        val live by s.showing.collectAsState()
        val ended by s.ended.collectAsState()
        if (ended && !handedOff) { finish(); return }

        if (typing) {
            AlertDialog(
                onDismissRequest = { typing = false },
                title = { Text("Type on your ${s.peerName}") },
                text = {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        placeholder = { Text("Tap a text box on the ${s.peerName} first") },
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        s.control(JSONObject().put("t", "text").put("s", text))
                        text = ""; typing = false
                    }) { Text("Send") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        s.control(JSONObject().put("t", "text").put("s", text))
                        s.control(JSONObject().put("t", "enter"))
                        text = ""; typing = false
                    }) { Text("Send + Enter") }
                }
            )
        }

        Column(
            Modifier.fillMaxSize().background(Color(0xFF121212)).systemBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(s.peerName, color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (!live && (st.startsWith("Disconnected") || st.startsWith("Couldn't"))) {
                    TextButton(onClick = { s.start() }) { Text("Try again", color = Color(0xFF8AB4F8)) }
                }
                androidx.compose.material3.FilledTonalButton(
                    onClick = { goFloating() },
                    colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF2B3A55), contentColor = Color(0xFFD6E4FF)
                    ),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    androidx.compose.material3.Icon(
                        androidx.compose.ui.res.painterResource(R.drawable.ic_m_float), contentDescription = null,
                        modifier = Modifier.padding(end = 6.dp).size(18.dp)
                    )
                    Text("Float")
                }
                androidx.compose.material3.IconButton(onClick = { s.close(); finish() }) {
                    androidx.compose.material3.Icon(
                        androidx.compose.ui.res.painterResource(R.drawable.ic_m_close), contentDescription = "Close",
                        tint = Color.White
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = true)
                        .clip(RoundedCornerShape(20.dp)).background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(h: SurfaceHolder) = s.attach(h.surface)
                                    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
                                    override fun surfaceDestroyed(h: SurfaceHolder) = s.detach(h.surface)
                                })
                                setOnTouchListener(TouchMapper { s.control(it) })
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (!live) {
                        Text(st, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp))
                    }
                }
            }
            if (inf != null && live) {
                Text(
                    inf ?: "", color = Color(0xFFFFD166), fontSize = 13.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            Row(
                Modifier.padding(vertical = 8.dp)
                    .clip(RoundedCornerShape(28.dp)).background(Color(0xFF1F1F23))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                NavIcon(R.drawable.ic_m_back, "Back") { s.key("back") }
                NavIcon(R.drawable.ic_m_home, "Home") { s.key("home") }
                NavIcon(R.drawable.ic_m_recents, "Recent apps") { s.key("recents") }
                NavIcon(R.drawable.ic_m_keyboard, "Type") { typing = true }
                NavIcon(R.drawable.ic_m_bell, "Notifications") { s.key("notifications") }
            }
        }
    }

    @Composable
    private fun NavIcon(icon: Int, label: String, onClick: () -> Unit) {
        androidx.compose.material3.IconButton(onClick = onClick) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(icon), contentDescription = label,
                tint = Color.White, modifier = Modifier.size(24.dp)
            )
        }
    }

    override fun onDestroy() {
        // Leaving the full window closes the session, unless it moved to the floating window.
        if (!handedOff && !isChangingConfigurations) session?.close()
        super.onDestroy()
    }
}

/**
 * Floating window that stays on top of other apps: drag it by its top bar, resize it from the
 * corner, shrink it to a bubble, tap ⤢ for the full window or ✕ to stop.
 */
class MirrorFloatService : Service() {
    companion object {
        fun show(ctx: Context) {
            ctx.startService(Intent(ctx, MirrorFloatService::class.java))
        }

        fun hide(ctx: Context) {
            ctx.stopService(Intent(ctx, MirrorFloatService::class.java))
        }
    }

    private var root: FrameLayout? = null
    private var panel: View? = null
    private var bubble: View? = null
    private var lp: WindowManager.LayoutParams? = null
    private var frame: FrameLayout? = null
    private var statusView: TextView? = null
    private var widthPx = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val s = MirrorSession.current
        if (s == null || s.closed || !Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (root == null) build(s)
        return START_NOT_STICKY
    }

    /** A round icon button with a soft press effect. */
    private fun iconButton(icon: Int, sizeDp: Float = 34f, tint: Int = 0xFFFFFFFF.toInt(), bg: Int = 0x22FFFFFF, onClick: () -> Unit) =
        android.widget.ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(tint)
            val pad = dp(sizeDp * 0.24f)
            setPadding(pad, pad, pad, pad)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x44FFFFFF),
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg) },
                null
            )
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply { marginStart = dp(4f); marginEnd = dp(4f) }
            setOnClickListener { onClick() }
        }

    /** Lets a view drag the whole floating window around. */
    @SuppressLint("ClickableViewAccessibility")
    private fun draggable(v: View, onTap: (() -> Unit)? = null) {
        v.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
            override fun onTouch(view: View, e: MotionEvent): Boolean {
                val p = lp ?: return false
                val r = root ?: return false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y; moved = false }
                    MotionEvent.ACTION_MOVE -> {
                        if (hypot(e.rawX - sx, e.rawY - sy) > dp(6f)) moved = true
                        p.x = ox + (e.rawX - sx).toInt(); p.y = oy + (e.rawY - sy).toInt()
                        try { getSystemService(WindowManager::class.java).updateViewLayout(r, p) } catch (_: Exception) {}
                    }
                    MotionEvent.ACTION_UP -> if (!moved) onTap?.invoke()
                }
                return true
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun build(s: MirrorSession) {
        val wm = getSystemService(WindowManager::class.java)
        widthPx = dp(270f)

        // Outer frame leaves room for the shadow.
        val outer = FrameLayout(this).apply { setPadding(dp(10f), dp(10f), dp(10f), dp(14f)) }

        // ----- the panel -----
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xF2202124.toInt()); cornerRadius = dp(22f).toFloat()
                setStroke(dp(1f), 0x33FFFFFF)
            }
            elevation = dp(10f).toFloat()
            setPadding(dp(8f), dp(6f), dp(8f), dp(8f))
        }

        // Grip + title + buttons. Drag anywhere on this bar to move the window.
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6f), dp(2f), 0, dp(6f))
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(View(this).apply {
            background = GradientDrawable().apply { setColor(0x55FFFFFF); cornerRadius = dp(2f).toFloat() }
        }, LinearLayout.LayoutParams(dp(28f), dp(4f)).apply { bottomMargin = dp(5f) })
        titleCol.addView(TextView(this).apply {
            text = s.peerName
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        })
        top.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(iconButton(R.drawable.ic_m_minimize, 30f) { setMinimized(true) })
        top.addView(iconButton(R.drawable.ic_m_full, 30f) {
            MirrorActivity.open(this, s.peerId)
            stopSelf()
        })
        top.addView(iconButton(R.drawable.ic_m_close, 30f, bg = 0x55E5484D) { s.close(); stopSelf() })
        draggable(top)
        card.addView(top)

        // The phone picture, with rounded corners.
        val pic = FrameLayout(this).apply {
            background = GradientDrawable().apply { setColor(0xFF000000.toInt()); cornerRadius = dp(16f).toFloat() }
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dp(16f).toFloat())
                }
            }
            clipToOutline = true
        }
        val sv = SurfaceView(this).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) = s.attach(h.surface)
                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
                override fun surfaceDestroyed(h: SurfaceHolder) = s.detach(h.surface)
            })
            setOnTouchListener(TouchMapper { s.control(it) })
            if (Build.VERSION.SDK_INT >= 31) {
                outlineProvider = pic.outlineProvider
                clipToOutline = true
            }
        }
        pic.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val status = TextView(this).apply {
            setTextColor(0xDDFFFFFF.toInt()); textSize = 13f; gravity = Gravity.CENTER
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        }
        pic.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(pic, LinearLayout.LayoutParams(widthPx, (widthPx / s.aspect.value).toInt()))
        frame = pic
        statusView = status

        // Navigation bar + resize grip.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8f), 0, 0)
        }
        bottom.addView(View(this), LinearLayout.LayoutParams(dp(30f), 1))
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bottom.addView(iconButton(R.drawable.ic_m_back, 38f) { s.key("back") })
        bottom.addView(iconButton(R.drawable.ic_m_home, 38f) { s.key("home") })
        bottom.addView(iconButton(R.drawable.ic_m_recents, 38f) { s.key("recents") })
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val grip = iconButton(R.drawable.ic_m_resize, 30f, tint = 0x99FFFFFF.toInt(), bg = 0x00000000) {}
        grip.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f; var sw = 0
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { sx = e.rawX; sw = widthPx }
                    MotionEvent.ACTION_MOVE -> {
                        val maxW = (resources.displayMetrics.widthPixels * 0.9f).toInt()
                        widthPx = (sw + (e.rawX - sx).toInt()).coerceIn(dp(170f), maxW)
                        resize(s.aspect.value)
                    }
                }
                return true
            }
        })
        bottom.addView(grip)
        card.addView(bottom)
        outer.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ----- the bubble (minimized) -----
        val bub = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                colors = intArrayOf(0xFF3B82F6.toInt(), 0xFF6366F1.toInt())
                gradientType = GradientDrawable.LINEAR_GRADIENT
                orientation = GradientDrawable.Orientation.TL_BR
            }
            elevation = dp(10f).toFloat()
            visibility = View.GONE
        }
        bub.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_m_phone)
            setColorFilter(0xFFFFFFFF.toInt())
        }, FrameLayout.LayoutParams(dp(26f), dp(26f), Gravity.CENTER))
        draggable(bub) { setMinimized(false) }
        outer.addView(bub, FrameLayout.LayoutParams(dp(58f), dp(58f)))

        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Not focusable: the rest of the tablet keeps working normally around it.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(24f); y = dp(80f) }
        wm.addView(outer, params)
        root = outer
        panel = card
        bubble = bub
        lp = params

        scope.launch { s.aspect.collect { resize(it) } }
        scope.launch {
            s.showing.collect { live -> statusView?.visibility = if (live) View.GONE else View.VISIBLE }
        }
        scope.launch { s.status.collect { statusView?.text = it } }
        scope.launch { s.ended.collect { if (it) stopSelf() } }
    }

    /** Shrinks the window to a small bubble (or opens it again). */
    private fun setMinimized(min: Boolean) {
        panel?.visibility = if (min) View.GONE else View.VISIBLE
        bubble?.visibility = if (min) View.VISIBLE else View.GONE
        val r = root ?: return
        val p = lp ?: return
        try { getSystemService(WindowManager::class.java).updateViewLayout(r, p) } catch (_: Exception) {}
    }

    private fun resize(aspect: Float) {
        val f = frame ?: return
        f.layoutParams = f.layoutParams.apply {
            width = widthPx
            height = (widthPx / aspect).toInt()
        }
        f.requestLayout()
        val r = root ?: return
        val p = lp ?: return
        try { getSystemService(WindowManager::class.java).updateViewLayout(r, p) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        scope.cancel()
        root?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: Exception) {} }
        root = null
        super.onDestroy()
    }
}
