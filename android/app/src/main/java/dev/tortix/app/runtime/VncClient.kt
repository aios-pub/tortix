package dev.tortix.app.runtime

import android.graphics.Bitmap
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Minimal RFB 3.8 VNC client for the in-app desktop view.
 *
 * Connects to the Xvnc that tortix-init starts inside the userland
 * (localhost :1, SecurityTypes None) and requests raw encoding — fine over
 * loopback, and the pixel layout (RGB565 little-endian) maps directly onto an
 * Android RGB_565 Bitmap buffer, so updates are a straight memory copy.
 *
 * Xvnc's `-localhost` binds whichever loopback family it resolves first — on
 * some devices that is ::1, not 127.0.0.1 — so both are tried in turn and the
 * working one is remembered for reconnects.
 */
class VncClient(private val port: Int) {

    private val hosts = listOf("127.0.0.1", "::1")
    private var preferredHost: String? = null

    @Volatile private var socket: Socket? = null
    @Volatile private var running = false
    private var din: DataInputStream? = null
    private var dout: DataOutputStream? = null
    private val sendLock = Any()
    private val frameLock = Any()
    private var framebuffer: Bitmap? = null
    private var frameBuf: ByteBuffer? = null
    @Volatile private var fbW = 0
    @Volatile private var fbH = 0

    var onServerInit: ((width: Int, height: Int, name: String) -> Unit)? = null
    var onFrame: ((Bitmap) -> Unit)? = null

    /** Blocks for the whole session; call from a worker thread. Returns null when
     *  [stop] ended the session cleanly, otherwise the failure reason. */
    fun start(): String? {
        running = true
        var reason: String? = null
        try {
            connectLoopback()
            din = DataInputStream(BufferedInputStream(socket!!.getInputStream(), 65536))
            dout = DataOutputStream(BufferedOutputStream(socket!!.getOutputStream(), 65536))

            // 1. ProtocolVersion
            val ver = ByteArray(12)
            din!!.readFully(ver)
            dout!!.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
            dout!!.flush()

            // 2. Security types — the in-image Xvnc runs with SecurityTypes None.
            val count = din!!.readUnsignedByte()
            val types = ByteArray(count) { din!!.readByte() }
            if (types.none { it.toInt() == 1 }) {
                throw IOException("server requires VNC auth: ${types.joinToString()}")
            }
            dout!!.writeByte(1)
            dout!!.flush()
            val secResult = din!!.readInt()
            if (secResult != 0) throw IOException("security handshake failed ($secResult)")

            // 3. ClientInit (shared)
            dout!!.writeByte(1)
            dout!!.flush()

            // 4. ServerInit
            val w = din!!.readUnsignedShort()
            val h = din!!.readUnsignedShort()
            din!!.skipBytes(16) // server pixel format (we override below)
            val nameLen = din!!.readInt()
            val nameBytes = ByteArray(nameLen)
            din!!.readFully(nameBytes)

            fbW = w
            fbH = h
            synchronized(frameLock) {
                framebuffer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                    // Raw updates carry no alpha (the unused byte stays 0); treat
                    // the bitmap as opaque or every pixel renders transparent.
                    setHasAlpha(false)
                }
                frameBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.LITTLE_ENDIAN)
            }
            onServerInit?.invoke(w, h, String(nameBytes, Charsets.ISO_8859_1))

            // 5. Our pixel format: 32bpp depth-24 (TigerVNC rejects 16bpp with
            // "Invalid pixel format"). Shifts are chosen so a little-endian pixel's
            // bytes land as [R,G,B,0] - exactly Android's ARGB_8888 row layout.
            synchronized(sendLock) {
                val pf = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
                pf.put(0.toByte()) // SetPixelFormat
                pf.put(ByteArray(3))
                pf.put(32.toByte()) // bits-per-pixel
                pf.put(24.toByte()) // depth
                pf.put(0.toByte()) // little-endian
                pf.put(1.toByte()) // true colour
                pf.putShort(255) // red max
                pf.putShort(255) // green max
                pf.putShort(255) // blue max
                pf.putShort(0) // red shift
                pf.putShort(8) // green shift
                pf.putShort(16) // blue shift
                // 20 bytes total: 4-byte message header + the 16-byte pixel format
                // (no trailing padding - the old extra 3 bytes overflowed the buffer
                // and desynced the protocol on every connect).
                dout!!.write(pf.array())
                // 6. Encodings: raw only (loopback).
                dout!!.writeByte(2)
                dout!!.writeByte(0)
                dout!!.writeShort(1)
                dout!!.writeInt(0)
                // 7. First full-frame update request
                writeFramebufferRequest(false)
                dout!!.flush()
            }

            // 8. Message loop
            while (running) {
                when (din!!.readUnsignedByte()) {
                    0 -> readFramebufferUpdate()
                    2 -> din!!.readUnsignedByte() // Bell
                    6 -> { // ServerCutText → desktop clipboard
                        din!!.skipBytes(3)
                        val len = din!!.readInt()
                        if (len > 0) {
                            val text = ByteArray(len)
                            din!!.readFully(text)
                            onClipboard?.invoke(String(text, Charsets.ISO_8859_1))
                        }
                    }
                    else -> throw IOException("unknown message type from server")
                }
            }
        } catch (e: Exception) {
            if (running) reason = e.message ?: e.toString()
        } finally {
            runCatching { socket?.close() }
        }
        return reason
    }

    /** Opens the session socket against the remembered host first, then every
     *  other loopback family; throws the last failure when none accepts. */
    private fun connectLoopback() {
        val candidates = listOfNotNull(preferredHost) + hosts.filter { it != preferredHost }
        var lastError: IOException? = null
        for (host in candidates) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                // Loopback: a healthy connect returns in milliseconds; 3s is ample
                // and keeps the retry cycle fast on the failure path.
                s.connect(InetSocketAddress(host, port), 3000)
                socket = s
                preferredHost = host
                return
            } catch (e: IOException) {
                lastError = e
                runCatching { s.close() }
            }
        }
        throw lastError ?: IOException("no loopback address available")
    }

    var onClipboard: ((String) -> Unit)? = null

    fun requestFullUpdate() {
        synchronized(sendLock) {
            runCatching { writeFramebufferRequest(false); dout!!.flush() }
        }
    }

    fun requestIncrementalUpdate() {
        synchronized(sendLock) {
            runCatching { writeFramebufferRequest(true); dout!!.flush() }
        }
    }

    /** buttonMask: 1 = left, 2 = middle, 4 = right, 8/16 = scroll up/down */
    fun pointerEvent(x: Float, y: Float, buttonMask: Int) {
        synchronized(sendLock) {
            runCatching {
                dout!!.writeByte(5)
                dout!!.writeByte(buttonMask)
                dout!!.writeShort(x.toInt().coerceIn(0, 65535))
                dout!!.writeShort(y.toInt().coerceIn(0, 65535))
                dout!!.flush()
            }
        }
    }

    /** keysym: Latin-1 chars map to their code point; specials live in 0xFFxx. */
    fun keyEvent(keysym: Int, down: Boolean) {
        synchronized(sendLock) {
            runCatching {
                dout!!.writeByte(4)
                dout!!.writeByte(if (down) 1 else 0)
                dout!!.writeShort(0)
                dout!!.writeInt(keysym)
                dout!!.flush()
            }
        }
    }

    fun clientCutText(text: String) {
        synchronized(sendLock) {
            runCatching {
                val bytes = text.toByteArray(Charsets.ISO_8859_1)
                dout!!.writeByte(6)
                dout!!.write(ByteArray(3))
                dout!!.writeInt(bytes.size)
                dout!!.write(bytes)
                dout!!.flush()
            }
        }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
    }

    private fun writeFramebufferRequest(incremental: Boolean) {
        dout!!.writeByte(3)
        dout!!.writeByte(if (incremental) 1 else 0)
        dout!!.writeShort(0)
        dout!!.writeShort(0)
        dout!!.writeShort(fbW)
        dout!!.writeShort(fbH)
    }

    private fun readFramebufferUpdate() {
        din!!.readUnsignedByte() // padding
        val rects = din!!.readUnsignedShort()
        repeat(rects) {
            val x = din!!.readUnsignedShort()
            val y = din!!.readUnsignedShort()
            val w = din!!.readUnsignedShort()
            val h = din!!.readUnsignedShort()
            val encoding = din!!.readInt()
            if (encoding != 0) throw IOException("unsupported encoding $encoding")
            val rowBytes = w * 4
            val rect = ByteBuffer.allocate(rowBytes * h)
            din!!.readFully(rect.array(), 0, rowBytes * h)
            val fb = frameBuf!!
            synchronized(frameLock) {
                if (w == fbW) {
                    fb.position(4 * (y * fbW + x))
                    fb.put(rect.array(), 0, rowBytes * h)
                } else {
                    for (r in 0 until h) {
                        fb.position(4 * ((y + r) * fbW + x))
                        fb.put(rect.array(), r * rowBytes, rowBytes)
                    }
                }
                fb.position(0)
                framebuffer?.copyPixelsFromBuffer(fb)
            }
            onFrame?.invoke(framebuffer!!)
        }
    }
}
