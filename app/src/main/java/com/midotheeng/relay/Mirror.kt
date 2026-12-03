package com.midotheeng.relay

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Screen mirroring link between two of your devices, straight over Wi-Fi.
 * Both sides prove they share your devices' secret, then everything is encrypted.
 *
 * Messages: [type u8][length u32][payload]
 */
object Mirror {
    const val PORT = 47833
    private val MAGIC = "RLM1".toByteArray()

    // phone → tablet
    const val T_CONFIG = 1   // {"w":..,"h":..}
    const val T_CODEC = 2    // H.264 SPS/PPS
    const val T_FRAME = 3    // [flags u8][pts i64][H.264 data]
    const val T_INFO = 5     // {"msg":"..."}
    // tablet → phone
    const val T_CONTROL = 10 // {"t":"tap",...}
    const val T_BYE = 4

    class Channel(val socket: Socket, val input: DataInputStream, val output: DataOutputStream) {
        fun send(type: Int, data: ByteArray, off: Int = 0, len: Int = data.size) {
            synchronized(output) {
                output.writeByte(type)
                output.writeInt(len)
                output.write(data, off, len)
                output.flush()
            }
        }

        fun close() {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private class CtrOut(out: OutputStream, private val ctr: Ctr) : FilterOutputStream(out) {
        override fun write(b: Int) {
            val a = byteArrayOf(b.toByte()); ctr.apply(a, 0, 1); out.write(a)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val c = b.copyOfRange(off, off + len); ctr.apply(c, 0, len); out.write(c)
        }
    }

    private class CtrIn(inp: InputStream, private val ctr: Ctr) : FilterInputStream(inp) {
        override fun read(): Int {
            val r = `in`.read()
            if (r < 0) return r
            val a = byteArrayOf(r.toByte()); ctr.apply(a, 0, 1)
            return a[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = `in`.read(b, off, len)
            if (n > 0) ctr.apply(b, off, n)
            return n
        }
    }

    private fun random16() = ByteArray(16).also { SecureRandom().nextBytes(it) }

    private fun tag(keys: Keys, label: String, vararg parts: ByteArray): ByteArray {
        val m = keys.newMac()
        m.update(label.toByteArray())
        parts.forEach { m.update(it) }
        return m.doFinal().copyOf(16)
    }

    /** Viewer side (tablet): connect to the device being shown. */
    fun connect(host: String, keys: Keys, timeoutMs: Int = 2000): Channel {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, PORT), timeoutMs)
            s.soTimeout = 15_000
            val raw = s.getOutputStream()
            val rin = DataInputStream(BufferedInputStream(s.getInputStream(), 65536))
            val ivC = random16()
            raw.write(MAGIC); raw.write(ivC); raw.write(tag(keys, "mirror-hello", ivC)); raw.flush()
            val m = ByteArray(4); rin.readFully(m)
            if (!m.contentEquals(MAGIC)) throw IOException("Not a Relay screen")
            val ivS = ByteArray(16); rin.readFully(ivS)
            val t = ByteArray(16); rin.readFully(t)
            if (!MessageDigest.isEqual(t, tag(keys, "mirror-ok", ivS, ivC))) throw WrongSpace()
            s.soTimeout = 0
            return Channel(
                s,
                DataInputStream(CtrIn(rin, Ctr(keys.enc, ivS))),
                DataOutputStream(BufferedOutputStream(CtrOut(raw, Ctr(keys.enc, ivC)), 65536)),
            )
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }

    /** Host side (phone): check the viewer belongs to your devices. Null if not. */
    fun accept(s: Socket, keys: Keys): Channel? {
        s.tcpNoDelay = true
        s.soTimeout = 10_000
        val rin = DataInputStream(BufferedInputStream(s.getInputStream(), 65536))
        val raw = s.getOutputStream()
        val m = ByteArray(4); rin.readFully(m)
        if (!m.contentEquals(MAGIC)) return null
        val ivC = ByteArray(16); rin.readFully(ivC)
        val t = ByteArray(16); rin.readFully(t)
        if (!MessageDigest.isEqual(t, tag(keys, "mirror-hello", ivC))) return null
        val ivS = random16()
        raw.write(MAGIC); raw.write(ivS); raw.write(tag(keys, "mirror-ok", ivS, ivC)); raw.flush()
        s.soTimeout = 0
        return Channel(
            s,
            DataInputStream(CtrIn(rin, Ctr(keys.enc, ivC))),
            DataOutputStream(BufferedOutputStream(CtrOut(raw, Ctr(keys.enc, ivS)), 65536)),
        )
    }
}
