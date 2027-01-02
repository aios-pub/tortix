package dev.tortix.app.runtime

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Where [RfbClient] puts the pixels it receives: 4 bytes per pixel in the order
 *  R, G, B, pad (little-endian RGB888), row-major, `width * 4` bytes per row —
 *  the exact memory layout of an Android ARGB_8888 bitmap, so no conversion is
 *  needed anywhere. All calls come from the client's reader thread. */
interface FrameSink {
    /** (Re)allocates the storage for a [width]x[height] framebuffer; called once,
     *  after the handshake and before [pixels] is first used. */
    fun reset(width: Int, height: Int)

    /** Writable pixel storage holding at least `width * height * 4` bytes. */
    fun pixels(): ByteBuffer

    /** A whole FramebufferUpdate has been written into [pixels]; show it. */
    fun present()
}

/** Client → server messages of RFB 3.8 (RFC 6143 §7), encoded into byte arrays
 *  with no I/O so tests can check the exact wire bytes against the server's
 *  decoder (TigerVNC reads them with `PixelFormat::read()` + `isSane()`). */
internal object Rfb {
    const val RAW = 0

    private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)

    /** The 16-byte PIXEL_FORMAT structure (§7.5.1) for the only format this client
     *  renders: 32 bits per pixel, depth 24, little-endian, true colour, 255 per
     *  channel, shifts red 0 / green 8 / blue 16 — so a pixel's bytes in memory
     *  are R, G, B, pad, which is what TigerVNC's `is888()` fast path emits.
     *
     *  Field widths are the classic trap: the three shifts are **one byte each**,
     *  followed by 3 padding bytes. Sent as 2-byte shorts (as this client once
     *  did), the server decodes overlapping channels and drops the connection
     *  with "Invalid pixel format" on every attempt. */
    fun pixelFormat(): ByteArray = buffer(16).apply {
        put(32.toByte()) // bits-per-pixel
        put(24.toByte()) // depth
        put(0.toByte()) // big-endian flag
        put(1.toByte()) // true-colour flag
        putShort(255) // red-max
        putShort(255) // green-max
        putShort(255) // blue-max
        put(0.toByte()) // red-shift
        put(8.toByte()) // green-shift
        put(16.toByte()) // blue-shift
        put(ByteArray(3)) // padding
    }.array()

    fun setPixelFormat(): ByteArray = buffer(20).apply {
        put(0.toByte()) // message type
        put(ByteArray(3)) // padding
        put(pixelFormat())
    }.array()

    fun setEncodings(vararg encodings: Int): ByteArray = buffer(4 + 4 * encodings.size).apply {
        put(2.toByte()) // message type
        put(0.toByte()) // padding
        putShort(encodings.size.toShort())
        for (e in encodings) putInt(e)
    }.array()

    fun framebufferUpdateRequest(incremental: Boolean, x: Int, y: Int, w: Int, h: Int): ByteArray =
        buffer(10).apply {
            put(3.toByte()) // message type
            put(if (incremental) 1.toByte() else 0.toByte())
            putShort(x.toShort())
            putShort(y.toShort())
            putShort(w.toShort())
            putShort(h.toShort())
        }.array()

    /** buttonMask bits: 1 left, 2 middle, 4 right, 8 wheel up, 16 wheel down. */
    fun pointerEvent(x: Int, y: Int, buttonMask: Int): ByteArray = buffer(6).apply {
        put(5.toByte()) // message type
        put(buttonMask.toByte())
        putShort(x.coerceIn(0, 65535).toShort())
        putShort(y.coerceIn(0, 65535).toShort())
    }.array()

    /** keysym: Latin-1 characters are their code point; specials live in 0xFFxx. */
    fun keyEvent(keysym: Int, down: Boolean): ByteArray = buffer(8).apply {
        put(4.toByte()) // message type
        put(if (down) 1.toByte() else 0.toByte())
        putShort(0) // padding
        putInt(keysym)
    }.array()

    fun clientCutText(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        return buffer(8 + bytes.size).apply {
            put(6.toByte()) // message type
            put(ByteArray(3)) // padding
            putInt(bytes.size)
            put(bytes)
        }.array()
    }
}

/** Minimal RFB 3.8 client for the in-app desktop view.
 *
 * Connects to the Xvnc that tortix-init starts inside the userland (loopback,
 * SecurityTypes None) and asks for the raw encoding — over loopback that is the
 * fastest option, and the pixel layout lands straight in the [FrameSink] buffer.
 * Pure JVM (no Android classes), so the wire protocol is unit-tested against a
 * scripted server.
 *
 * Xvnc's `-localhost` binds whichever loopback family it resolves first — on
 * some devices that is ::1, not 127.0.0.1 — so both are tried in turn and the
 * working one is remembered for reconnects.
 */
class RfbClient(private val port: Int, private val sink: FrameSink) {

    private val hosts = listOf("127.0.0.1", "::1")
    private var preferredHost: String? = null

    @Volatile private var socket: Socket? = null
    @Volatile private var running = false
    private var din: DataInputStream? = null
    @Volatile private var dout: DataOutputStream? = null
    private val sendLock = Any()
    @Volatile private var fbW = 0
    @Volatile private var fbH = 0

    /** Scratch for one raw rectangle; grown on demand. Reader thread only. */
    private var rectBuf = ByteArray(256 * 1024)

    var onServerInit: ((width: Int, height: Int, name: String) -> Unit)? = null
    var onClipboard: ((String) -> Unit)? = null

    /** Blocks for the whole session; call from a worker thread. Returns null when
     *  [stop] ended the session cleanly, otherwise the failure reason. */
    fun start(): String? {
        running = true
        var reason: String? = null
        try {
            val s = connectLoopback()
            din = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
            dout = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64 * 1024))
            handshake()
            // Only now may queued input reach the wire: it has to stay behind the
            // handshake, and nothing queued for an older session is worth sending.
            outbox.clear()
            startSender(++session)
            messageLoop()
        } catch (e: Exception) {
            if (running) reason = e.message ?: e.toString()
        } finally {
            session++ // releases the sender thread once it has drained the queue
            runCatching { socket?.close() }
        }
        return reason
    }

    /** Opens the session socket against the remembered host first, then every
     *  other loopback family; throws the last failure when none accepts.
     *
     *  `Proxy.NO_PROXY` on purpose: the default `Socket()` is proxy-aware and,
     *  with a system proxy or tunnel present, a connect to ::1 can "succeed"
     *  without the server ever seeing it — the next read then hits EOF. Loopback
     *  traffic must never be routed through anything. */
    private fun connectLoopback(): Socket {
        val candidates = listOfNotNull(preferredHost) + hosts.filter { it != preferredHost }
        var lastError: IOException? = null
        for (host in candidates) {
            val s = Socket(Proxy.NO_PROXY)
            try {
                s.tcpNoDelay = true
                // Loopback: a healthy connect returns in milliseconds; 3s is ample
                // and keeps the retry cycle fast on the failure path.
                s.connect(InetSocketAddress(host, port), 3000)
                if (!running) throw IOException("stopped")
                socket = s
                preferredHost = host
                return s
            } catch (e: IOException) {
                lastError = e
                runCatching { s.close() }
            }
        }
        throw lastError ?: IOException("no loopback address available")
    }

    private fun handshake() {
        val input = din!!
        val output = dout!!

        // 1. Protocol version: the in-image Xvnc speaks 3.8 and both sides settle
        //    on the lower of the two offered versions.
        val ver = ByteArray(12)
        input.readFully(ver)
        val serverVersion = String(ver, Charsets.US_ASCII)
        val serverMinor = serverVersion.substring(8, 11).toIntOrNull()
            ?: throw IOException("not a VNC server: '$serverVersion'")
        if (serverMinor < 8) throw IOException("unsupported RFB version: '$serverVersion'")
        output.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
        output.flush()

        // 2. Security: the in-image Xvnc runs with SecurityTypes None (type 1).
        val count = input.readUnsignedByte()
        if (count == 0) {
            // §7.1.2: no types at all means failure, followed by the reason.
            throw IOException("server refused the connection: ${readText(input, input.readInt())}")
        }
        val types = ByteArray(count)
        input.readFully(types)
        if (types.none { it.toInt() == 1 }) {
            throw IOException(
                "server requires VNC authentication (types ${types.joinToString()}); " +
                    "the in-app viewer only connects to the image's own Xvnc",
            )
        }
        output.writeByte(1)
        output.flush()
        val securityResult = input.readInt()
        if (securityResult != 0) throw IOException("security handshake failed ($securityResult)")

        // 3. ClientInit: share the desktop with any other viewer (the web one).
        output.writeByte(1)
        output.flush()

        // 4. ServerInit
        val w = input.readUnsignedShort()
        val h = input.readUnsignedShort()
        input.skipBytes(16) // the server's pixel format; replaced by ours below
        val name = readText(input, input.readInt())
        if (w == 0 || h == 0) throw IOException("server announced an empty framebuffer (${w}x$h)")
        fbW = w
        fbH = h
        sink.reset(w, h)
        onServerInit?.invoke(w, h, name)

        // 5. Our pixel format, the raw encoding, and the first (full) update request.
        send(Rfb.setPixelFormat())
        send(Rfb.setEncodings(Rfb.RAW))
        send(Rfb.framebufferUpdateRequest(incremental = false, x = 0, y = 0, w = w, h = h))
    }

    private fun messageLoop() {
        val input = din!!
        while (running) {
            val type = input.readUnsignedByte()
            when (type) {
                0 -> readFramebufferUpdate()
                1 -> readColourMapEntries()
                2 -> input.skipBytes(1) // Bell: a single pad byte
                3 -> { // ServerCutText → desktop clipboard
                    input.skipBytes(3)
                    val len = input.readInt()
                    // The top bit marks the extended-clipboard format, which this
                    // client never negotiates; the payload length is the same.
                    val text = readText(input, len and 0x7FFFFFFF)
                    if (len >= 0) onClipboard?.invoke(text)
                }
                150 -> Unit // EndOfContinuousUpdates: no payload
                else -> throw IOException("unsupported server message type $type")
            }
        }
    }

    private fun readColourMapEntries() {
        din!!.skipBytes(1)
        din!!.readUnsignedShort() // first colour map entry
        val count = din!!.readUnsignedShort()
        din!!.skipBytes(count * 6)
    }

    private fun readText(input: DataInputStream, len: Int): String {
        if (len < 0 || len > 1 shl 20) throw IOException("unreasonable string length $len")
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return String(bytes, Charsets.ISO_8859_1)
    }

    private fun readFramebufferUpdate() {
        val input = din!!
        input.skipBytes(1) // padding
        val rects = input.readUnsignedShort()
        val fb = sink.pixels()
        repeat(rects) {
            val x = input.readUnsignedShort()
            val y = input.readUnsignedShort()
            val w = input.readUnsignedShort()
            val h = input.readUnsignedShort()
            val encoding = input.readInt()
            if (encoding != Rfb.RAW) throw IOException("server sent encoding $encoding, which was not requested")
            if (w == 0 || h == 0) return@repeat
            if (x + w > fbW || y + h > fbH) {
                throw IOException("rectangle $x,$y ${w}x$h lies outside the ${fbW}x$fbH framebuffer")
            }
            val rowBytes = w * 4
            val size = rowBytes * h
            if (rectBuf.size < size) rectBuf = ByteArray(size)
            input.readFully(rectBuf, 0, size)
            if (x == 0 && w == fbW) {
                fb.position(y * rowBytes)
                fb.put(rectBuf, 0, size)
            } else {
                for (r in 0 until h) {
                    fb.position(4 * ((y + r) * fbW + x))
                    fb.put(rectBuf, r * rowBytes, rowBytes)
                }
            }
        }
        // One present per update, not per rectangle: a frame typically arrives
        // as dozens of rects and each present copies the whole framebuffer.
        if (rects > 0) sink.present()

        // RFB is request-driven: the server answers each request with exactly one
        // update, so the next (incremental) one must be asked for right away or
        // the desktop freezes after the first frame.
        send(Rfb.framebufferUpdateRequest(incremental = true, x = 0, y = 0, w = fbW, h = fbH))
    }

    /** Input from the UI thread lands here; the socket is only ever written from
     *  background threads. Android forbids network on the main thread
     *  (NetworkOnMainThreadException) and pointer input is handled there, so a
     *  direct write silently ate every touch. */
    private val outbox = LinkedBlockingQueue<ByteArray>()

    /** Identifies the current session so a sender thread from an earlier one
     *  ends instead of lingering. Reader thread only (plus the sender reading). */
    @Volatile private var session = 0

    /** Why the last input send failed, for the UI to surface; null while fine. */
    @Volatile var lastSendError: String? = null
        private set

    private fun startSender(mySession: Int) {
        thread(name = "rfb-sender", isDaemon = true) {
            while ((running && session == mySession) || !outbox.isEmpty()) {
                val message = outbox.poll(250, TimeUnit.MILLISECONDS) ?: continue
                synchronized(sendLock) {
                    runCatching {
                        val output = dout ?: throw IOException("not connected")
                        output.write(message)
                        output.flush()
                    }.onFailure { lastSendError = it.toString() }
                }
            }
        }
    }

    private fun send(message: ByteArray) {
        synchronized(sendLock) {
            dout!!.write(message)
            dout!!.flush()
        }
    }

    /** buttonMask: 1 left, 2 middle, 4 right, 8 wheel up, 16 wheel down */
    fun pointerEvent(x: Int, y: Int, buttonMask: Int) {
        outbox.offer(Rfb.pointerEvent(x, y, buttonMask))
    }

    /** keysym: Latin-1 chars map to their code point; specials live in 0xFFxx. */
    fun keyEvent(keysym: Int, down: Boolean) {
        outbox.offer(Rfb.keyEvent(keysym, down))
    }

    fun clientCutText(text: String) {
        outbox.offer(Rfb.clientCutText(text))
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
    }
}
