package com.midotheeng.relay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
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
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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

/** A window on this device showing another of your devices' screen, which you can touch to control. */
class MirrorActivity : ComponentActivity() {
    companion object {
        fun open(ctx: Context, peerId: String) {
            ctx.startActivity(
                Intent(ctx, MirrorActivity::class.java).putExtra("peer", peerId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private val status = mutableStateOf("")
    private val info = mutableStateOf<String?>(null)
    private val aspect = mutableStateOf(9f / 19.5f)
    private val showing = mutableStateOf(false)

    @Volatile private var chan: Mirror.Channel? = null
    @Volatile private var surface: Surface? = null
    @Volatile private var decoder: Decoder? = null
    @Volatile private var csd: ByteArray? = null
    @Volatile private var vw = 0
    @Volatile private var vh = 0
    @Volatile private var closed = false
    private val sendExec = Executors.newSingleThreadExecutor()
    private var peerId = ""
    private var peerName = "phone"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        peerId = intent.getStringExtra("peer") ?: run { finish(); return }
        val peer = Peers.state.value[peerId] ?: run { finish(); return }
        peerName = peer.name
        start()
        setContent { RelayTheme { Screen() } }
    }

    private fun start() {
        showing.value = false
        info.value = null
        status.value = "On your $peerName: tap “Start” to share its screen."
        RelayService.requestMirror(this, peerId)
        thread(name = "mirror-connect") { connectLoop() }
    }

    private fun keys(): Keys = RelayService.instance?.keys() ?: Keys(Prefs(this).spaceKey)

    private fun connectLoop() {
        val deadline = System.currentTimeMillis() + 75_000
        while (!closed && System.currentTimeMillis() < deadline) {
            val hosts = Peers.state.value[peerId]?.hosts ?: emptyList()
            for (h in hosts) {
                try {
                    val c = Mirror.connect(h, keys(), 1500)
                    chan = c
                    runOnUiThread { status.value = "Connecting…" }
                    readLoop(c)
                    return
                } catch (e: WrongSpace) {
                    runOnUiThread { status.value = "$peerName is linked to other devices." }
                    return
                } catch (_: Exception) {
                }
            }
            Thread.sleep(1000)
        }
        if (!closed) runOnUiThread {
            status.value = "Couldn't connect. Both devices need to be on the same Wi-Fi, and “Start” must be tapped on the $peerName."
        }
    }

    private fun readLoop(c: Mirror.Channel) {
        try {
            while (!closed) {
                val type = c.input.readUnsignedByte()
                val len = c.input.readInt()
                if (len < 0 || len > 20_000_000) break
                val data = ByteArray(len)
                c.input.readFully(data)
                when (type) {
                    Mirror.T_CONFIG -> {
                        val j = JSONObject(String(data))
                        vw = j.getInt("w"); vh = j.getInt("h")
                        runOnUiThread { aspect.value = vw.toFloat() / vh }
                    }
                    Mirror.T_CODEC -> { csd = data; rebuildDecoder() }
                    Mirror.T_FRAME -> {
                        if (len > 9) {
                            val pts = ByteBuffer.wrap(data, 1, 8).long
                            decoder?.feed(data, 9, len - 9, pts)
                            if (!showing.value) runOnUiThread { showing.value = true }
                        }
                    }
                    Mirror.T_INFO -> {
                        val msg = try { JSONObject(String(data)).optString("msg") } catch (_: Exception) { "" }
                        runOnUiThread { info.value = msg }
                    }
                }
            }
        } catch (e: Exception) {
            Log.d("RelayMirror", "stream ended: ${e.message}")
        }
        if (!closed) runOnUiThread {
            showing.value = false
            status.value = "Disconnected."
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
    }

    private fun control(j: JSONObject) {
        sendExec.execute {
            try { chan?.send(Mirror.T_CONTROL, j.toString().toByteArray()) } catch (_: Exception) {}
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surface = holder.surface
            rebuildDecoder()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            synchronized(this@MirrorActivity) {
                decoder?.release()
                decoder = null
                surface = null
            }
        }
    }

    /** Turns finger movements on the picture into taps, long presses and swipes on the other device. */
    @SuppressLint("ClickableViewAccessibility")
    private val touch = object : View.OnTouchListener {
        private val pts = ArrayList<FloatArray>()
        private var downAt = 0L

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
                    control(j)
                }
            }
            return true
        }
    }

    private fun key(k: String) = control(JSONObject().put("t", "key").put("k", k))

    @Composable
    private fun Screen() {
        var typing by remember { mutableStateOf(false) }
        var text by remember { mutableStateOf("") }
        val st by status
        val inf by info
        val ratio by aspect
        val live by showing

        if (typing) {
            AlertDialog(
                onDismissRequest = { typing = false },
                title = { Text("Type on your $peerName") },
                text = {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        placeholder = { Text("Tap a text box on the $peerName first") },
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        control(JSONObject().put("t", "text").put("s", text))
                        text = ""; typing = false
                    }) { Text("Send") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        control(JSONObject().put("t", "text").put("s", text))
                        control(JSONObject().put("t", "enter"))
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
                Text(peerName, color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (!live && st.startsWith("Disconnected") || st.startsWith("Couldn't")) {
                    TextButton(onClick = { start() }) { Text("Try again", color = Color(0xFF8AB4F8)) }
                }
                TextButton(onClick = { finish() }) { Text("Close", color = Color.White) }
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
                                holder.addCallback(surfaceCallback)
                                setOnTouchListener(touch)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (!live) {
                        Text(
                            st, color = Color.White, textAlign = TextAlign.Center,
                            modifier = Modifier.padding(24.dp)
                        )
                    }
                }
            }
            if (inf != null) {
                Text(inf ?: "", color = Color(0xFFFFD166), fontSize = 13.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp))
            }
            Row(
                Modifier.padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                NavButton("◁") { key("back") }
                NavButton("○") { key("home") }
                NavButton("▢") { key("recents") }
                NavButton("⌨") { typing = true }
                NavButton("🔔") { key("notifications") }
            }
        }
    }

    @Composable
    private fun NavButton(label: String, onClick: () -> Unit) {
        TextButton(onClick = onClick) { Text(label, color = Color.White, fontSize = 22.sp) }
    }

    override fun onDestroy() {
        closed = true
        val c = chan
        chan = null
        thread {
            try { c?.send(Mirror.T_BYE, ByteArray(0)) } catch (_: Exception) {}
            c?.close()
        }
        synchronized(this) { decoder?.release(); decoder = null }
        sendExec.shutdown()
        super.onDestroy()
    }
}
