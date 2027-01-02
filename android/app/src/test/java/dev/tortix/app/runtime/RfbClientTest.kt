package dev.tortix.app.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.AssumptionViolatedException
import org.junit.Test
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Runs [RfbClient] against a scripted RFB 3.8 server that decodes the client's
 *  bytes the way TigerVNC (the Xvnc inside the image) does. Every release up to
 *  0.1.19 shipped a wire-format bug that a test like this would have caught. */
class RfbClientTest {

    // ---- server-side decoding, exactly as TigerVNC does it -------------------

    /** Verbatim port of rfb::PixelFormat (common/rfb/PixelFormat.cxx): [read] is
     *  the wire layout, [sane] is `isSane()`, whose "no" is the
     *  "Invalid pixel format" disconnect seen on the device. */
    private class TigerPixelFormat {
        var bpp = 0
        var depth = 0
        var bigEndian = 0
        var trueColour = 0
        var redMax = 0
        var greenMax = 0
        var blueMax = 0
        var redShift = 0
        var greenShift = 0
        var blueShift = 0

        fun read(`in`: DataInputStream) {
            bpp = `in`.readUnsignedByte()
            depth = `in`.readUnsignedByte()
            bigEndian = `in`.readUnsignedByte()
            trueColour = `in`.readUnsignedByte()
            redMax = `in`.readUnsignedShort()
            greenMax = `in`.readUnsignedShort()
            blueMax = `in`.readUnsignedShort()
            redShift = `in`.readUnsignedByte()
            greenShift = `in`.readUnsignedByte()
            blueShift = `in`.readUnsignedByte()
            repeat(3) { `in`.readUnsignedByte() } // skip(3)
        }

        val sane: Boolean
            get() {
                if (bpp != 8 && bpp != 16 && bpp != 32) return false
                if (depth > bpp) return false
                if (trueColour == 0 && depth != 8) return false
                for (max in intArrayOf(redMax, greenMax, blueMax)) {
                    if ((max and (max + 1)) != 0) return false // must be 2^n - 1
                    if (max >= (1 shl 8)) return false // no channel above 8 bits
                }
                if (bits(redMax) + bits(greenMax) + bits(blueMax) > depth) return false
                if (bits(redMax) + redShift > bpp) return false
                if (bits(greenMax) + greenShift > bpp) return false
                if (bits(blueMax) + blueShift > bpp) return false
                if (((redMax shl redShift) and (greenMax shl greenShift)) != 0) return false
                if (((redMax shl redShift) and (blueMax shl blueShift)) != 0) return false
                if (((greenMax shl greenShift) and (blueMax shl blueShift)) != 0) return false
                return true
            }

        /** Position of the highest set bit, like TigerVNC's bits(). */
        private fun bits(value: Int) = 32 - Integer.numberOfLeadingZeros(value)
    }

    /** Decodes a SetPixelFormat message (type byte + 3 pad + 16-byte format). */
    private fun decodeSetPixelFormat(message: ByteArray): TigerPixelFormat {
        val `in` = DataInputStream(message.inputStream())
        assertEquals(0, `in`.readUnsignedByte())
        repeat(3) { assertEquals(0, `in`.readUnsignedByte()) }
        return TigerPixelFormat().also { it.read(`in`) }
    }

    @Test
    fun `SetPixelFormat is a sane 32bpp RGB888 under TigerVNC's rules`() {
        val message = Rfb.setPixelFormat()
        assertEquals(20, message.size)
        val pf = decodeSetPixelFormat(message)
        assertTrue("TigerVNC would reject this as 'Invalid pixel format'", pf.sane)
        assertEquals(32, pf.bpp)
        assertEquals(24, pf.depth)
        assertEquals(0, pf.bigEndian)
        assertEquals(1, pf.trueColour)
        assertEquals(255, pf.redMax)
        assertEquals(255, pf.greenMax)
        assertEquals(255, pf.blueMax)
        assertEquals(0, pf.redShift)
        assertEquals(8, pf.greenShift)
        assertEquals(16, pf.blueShift)
        // Nothing may follow the 16-byte format: extra bytes desync the stream.
        assertEquals(-1, DataInputStream(message.inputStream()).apply { skipBytes(20) }.read())
    }

    @Test
    fun `shifts written as 16-bit fields are the bug TigerVNC kept rejecting`() {
        fun legacy(bpp: Int, depth: Int, max: Int, r: Int, g: Int, b: Int, size: Int) =
            // Allocated at 23 like the original code; `size` is what actually went
            // on the wire (20 once the padding had been dropped).
            ByteBuffer.allocate(23).order(ByteOrder.BIG_ENDIAN).apply {
                put(0); put(ByteArray(3))
                put(bpp.toByte()); put(depth.toByte()); put(0); put(1)
                putShort(max.toShort()); putShort(max.toShort()); putShort(max.toShort())
                putShort(r.toShort()); putShort(g.toShort()); putShort(b.toShort()) // shifts, wrongly 2 bytes each
                put(ByteArray(3))
            }.array().copyOf(size)

        // <=0.1.15: 16bpp with the padding still present — green and blue overlapped.
        assertFalse(decodeSetPixelFormat(legacy(16, 16, 31, 11, 5, 0, 23)).sane)
        // 0.1.16-0.1.19: padding removed to stop a buffer overflow — all three
        // channels collapsed onto bits 0-7 (the shifts decode as 0/0/0).
        assertFalse(decodeSetPixelFormat(legacy(32, 24, 255, 0, 8, 16, 20)).sane)
        // The same format with one-byte shifts — what Rfb sends now — passes.
        assertTrue(decodeSetPixelFormat(Rfb.setPixelFormat()).sane)
    }

    @Test
    fun `input messages match RFC 6143`() {
        assertArrayEquals(
            byteArrayOf(5, 4, 0, 10, 0, 20),
            Rfb.pointerEvent(10, 20, buttonMask = 4),
        )
        assertArrayEquals(
            byteArrayOf(4, 1, 0, 0, 0, 0, 0xFF.toByte(), 0x1B.toByte()),
            Rfb.keyEvent(0xFF1B, down = true),
        )
        assertArrayEquals(
            byteArrayOf(3, 1, 0, 0, 0, 0, 1, 0, 0, 32),
            Rfb.framebufferUpdateRequest(incremental = true, x = 0, y = 0, w = 256, h = 32),
        )
        assertArrayEquals(
            byteArrayOf(2, 0, 0, 1, 0, 0, 0, 0),
            Rfb.setEncodings(Rfb.RAW),
        )
    }

    // ---- scripted server ------------------------------------------------------

    private val RED = byteArrayOf(0xFF.toByte(), 0, 0, 0)
    private val GREEN = byteArrayOf(0, 0xFF.toByte(), 0, 0)
    private val BLUE = byteArrayOf(0, 0, 0xFF.toByte(), 0)
    private val WHITE = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0)

    /** Records what the client renders. */
    private class TestSink(framesToAwait: Int = 1) : FrameSink {
        var width = 0
        var height = 0
        var presented = 0
        val frames = CountDownLatch(framesToAwait)
        lateinit var buffer: ByteBuffer

        override fun reset(width: Int, height: Int) {
            this.width = width
            this.height = height
            buffer = ByteBuffer.allocate(width * height * 4)
        }

        override fun pixels() = buffer

        override fun present() {
            presented++
            frames.countDown()
        }

        fun pixel(x: Int, y: Int): ByteArray =
            ByteArray(4).also { buffer.position(4 * (y * width + x)); buffer.get(it) }
    }

    /** One-shot RFB 3.8 server on the loopback. [script] drives the connection
     *  with the helpers of [Conn] and asserts every byte the client sends;
     *  anything it throws fails the test through [Session.verify]. */
    private class FakeServer(host: String = "127.0.0.1", script: Conn.() -> Unit) : Closeable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName(host)).apply {
            soTimeout = 10_000
        }
        val port: Int get() = listener.localPort
        private val failure = AtomicReference<Throwable?>()
        private val thread = thread(isDaemon = true, name = "fake-xvnc") {
            try {
                listener.accept().use { socket ->
                    socket.soTimeout = 10_000
                    Conn(socket).use { it.script() }
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }

        override fun close() = listener.close()

        fun verify() {
            thread.join(15_000)
            failure.get()?.let { throw AssertionError("fake server failed: ${it.message}", it) }
        }
    }

    /** A client session running in the background. */
    private class Session(client: RfbClient) {
        private val end = AtomicReference<String?>()
        private val done = CountDownLatch(1)
        private val thread = thread(isDaemon = true, name = "client") {
            try {
                end.set(client.start())
            } finally {
                done.countDown()
            }
        }

        /** Why the session ended — null for a clean stop; blocks up to 10s. */
        fun endReason(): String? {
            assertTrue("the session never ended", done.await(10, TimeUnit.SECONDS))
            return end.get()
        }

        /** Waits for the server script to run to its end and for [sink] to present
         *  the scripted frames; reports whichever side fell short, and why. */
        fun verify(sink: TestSink, server: FakeServer) {
            try {
                server.verify()
            } catch (e: AssertionError) {
                fail("${e.message}; the client ended with: ${end.get()}")
            }
            if (!sink.frames.await(10, TimeUnit.SECONDS)) {
                fail("the client presented ${sink.presented} frame(s); session ended with: ${end.get()}")
            }
        }
    }

    private class Conn(socket: Socket) : Closeable {
        val `in` = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())

        fun readAscii(n: Int) = ByteArray(n).also { `in`.readFully(it) }.toString(Charsets.US_ASCII)
        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun readPixelFormat() = TigerPixelFormat().also { it.read(`in`) }

        /** FramebufferUpdateRequest → (incremental, [x, y, w, h]). */
        fun readUpdateRequest(): Pair<Boolean, IntArray> {
            assertEquals(3, `in`.readUnsignedByte())
            val incremental = `in`.readUnsignedByte() == 1
            val area = IntArray(4) { `in`.readUnsignedShort() }
            return incremental to area
        }

        /** Full handshake up to and including the client's SetEncodings, with the
         *  server sending the version first. */
        fun writeServerInit(width: Int, height: Int, name: String = "xfce") {
            writeAscii("RFB 003.008\n")
            handshakeRest(width, height, name)
        }

        /** Handshake for a server that has already sent its version. */
        fun handshakeRest(width: Int, height: Int, name: String = "xfce") {
            assertEquals("RFB 003.008\n", readAscii(12))
            out.write(byteArrayOf(1, 1)) // one security type: None
            assertEquals(1, `in`.readUnsignedByte()) // client picks None
            out.writeInt(0) // SecurityResult: OK
            assertEquals(1, `in`.readUnsignedByte()) // ClientInit: shared
            out.writeShort(width)
            out.writeShort(height)
            out.write(Rfb.pixelFormat()) // the server's own format; overridden below
            val bytes = name.toByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            assertEquals(0, `in`.readUnsignedByte()) // SetPixelFormat type
            repeat(3) { assertEquals(0, `in`.readUnsignedByte()) } // padding
            assertTrue("TigerVNC would reject the client's pixel format", readPixelFormat().sane)
            assertEquals(2, `in`.readUnsignedByte()) // SetEncodings
            `in`.readUnsignedByte()
            val encodings = List(`in`.readUnsignedShort()) { `in`.readInt() }
            assertTrue("raw must be offered", Rfb.RAW in encodings)
        }

        fun startUpdate(rects: Int) {
            out.writeByte(0)
            out.writeByte(0)
            out.writeShort(rects)
        }

        fun writeRawRect(x: Int, y: Int, w: Int, h: Int, pixel: (x: Int, y: Int) -> ByteArray) {
            out.writeShort(x); out.writeShort(y); out.writeShort(w); out.writeShort(h)
            out.writeInt(Rfb.RAW)
            for (r in 0 until h) for (c in 0 until w) out.write(pixel(x + c, y + r))
        }

        fun flush() = out.flush()
        override fun close() = out.close()
    }

    @Test
    fun `handshake renders raw updates and keeps asking for the next one`() {
        val sink = TestSink(framesToAwait = 2)
        val server = FakeServer {
            writeServerInit(width = 4, height = 2)
            val (incremental, area) = readUpdateRequest()
            assertFalse("the first request is a full frame", incremental)
            assertArrayEquals(intArrayOf(0, 0, 4, 2), area)

            // Frame 1: a full-width rect and a narrower one, in one update.
            startUpdate(rects = 2)
            writeRawRect(0, 0, 4, 2) { _, y -> if (y == 0) RED else GREEN }
            writeRawRect(1, 1, 2, 1) { _, _ -> BLUE }
            flush()
            assertTrue("the follow-up request must be incremental", readUpdateRequest().first)

            // Frame 2: one pixel.
            startUpdate(rects = 1)
            writeRawRect(3, 0, 1, 1) { _, _ -> WHITE }
            flush()
            assertTrue(readUpdateRequest().first)
        }
        val init = CountDownLatch(1)
        val announced = AtomicReference<Triple<Int, Int, String>>()
        val client = RfbClient(server.port, sink).apply {
            onServerInit = { w, h, name ->
                announced.set(Triple(w, h, name))
                init.countDown()
            }
        }
        val session = Session(client)
        session.verify(sink, server)
        assertTrue("onServerInit must precede the frames", init.await(1, TimeUnit.SECONDS))
        assertEquals(Triple(4, 2, "xfce"), announced.get())

        assertArrayEquals(RED, sink.pixel(0, 0))
        assertArrayEquals(RED, sink.pixel(2, 0))
        assertArrayEquals(WHITE, sink.pixel(3, 0))
        assertArrayEquals(GREEN, sink.pixel(0, 1))
        assertArrayEquals(BLUE, sink.pixel(1, 1))
        assertArrayEquals(BLUE, sink.pixel(2, 1))
        assertArrayEquals(GREEN, sink.pixel(3, 1))
        assertEquals("one present per update, not per rectangle", 2, sink.presented)
        server.close()
    }

    @Test
    fun `bell, colour map, cut text and EndOfContinuousUpdates never desync the stream`() {
        val sink = TestSink(framesToAwait = 1)
        val clipboard = AtomicReference<String?>()
        val server = FakeServer {
            writeServerInit(width = 2, height = 1)
            readUpdateRequest()

            out.writeByte(2); out.writeByte(0) // Bell
            out.writeByte(1); out.writeByte(0) // SetColourMapEntries
            out.writeShort(0); out.writeShort(3)
            repeat(3 * 3) { out.writeShort(it + 1) }
            out.writeByte(3); out.write(ByteArray(3)) // ServerCutText (3 server→client; 6 is the client→server one)
            val text = "hello desktop".toByteArray()
            out.writeInt(text.size); out.write(text)
            out.writeByte(150) // EndOfContinuousUpdates
            startUpdate(rects = 1)
            writeRawRect(0, 0, 2, 1) { _, _ -> BLUE }
            flush()
            assertTrue(readUpdateRequest().first)
        }
        val client = RfbClient(server.port, sink).apply { onClipboard = { clipboard.set(it) } }
        Session(client).verify(sink, server)
        assertEquals("hello desktop", clipboard.get())
        assertArrayEquals(BLUE, sink.pixel(1, 0))
        server.close()
    }

    @Test
    fun `a rectangle outside the framebuffer fails the session instead of overflowing it`() {
        val server = FakeServer {
            writeServerInit(width = 4, height = 2)
            readUpdateRequest()
            startUpdate(rects = 1)
            writeRawRect(3, 0, 2, 1) { _, _ -> RED } // x 3..4 on a 4-wide screen
            flush()
        }
        val reason = RfbClient(server.port, TestSink()).start()
        assertNotNull(reason)
        assertTrue(reason!!, reason.contains("outside"))
        server.verify()
        server.close()
    }

    @Test
    fun `connects through IPv6 loopback when the IPv4 connect is refused`() {
        val accepted = CountDownLatch(1)
        val server = try {
            FakeServer(host = "::1") {
                accepted.countDown()
                assertEquals("RFB 003.008\n", readAscii(12))
                // and drop the connection right there
            }
        } catch (e: IOException) {
            throw AssumptionViolatedException("no IPv6 loopback on this machine: ${e.message}")
        }
        val reason = RfbClient(server.port, TestSink()).start()
        assertTrue("the ::1 listener must have been reached; session ended with: $reason", accepted.await(5, TimeUnit.SECONDS))
        assertNotNull(reason) // the script hung up, so the session ends with a reason
        assertFalse("must not be the refused IPv4 connect", reason!!.contains("refused", ignoreCase = true))
        server.close()
    }

    @Test
    fun `stop ends a live session cleanly`() {
        val sink = TestSink(framesToAwait = 1)
        val closedByClient = CountDownLatch(1)
        val server = FakeServer {
            writeServerInit(width = 1, height = 1)
            readUpdateRequest()
            startUpdate(rects = 1)
            writeRawRect(0, 0, 1, 1) { _, _ -> RED }
            flush()
            readUpdateRequest() // the client keeps asking while it runs …
            while (`in`.read() != -1) Unit // … until stop() closes its side
            closedByClient.countDown()
        }
        val client = RfbClient(server.port, sink)
        val session = Session(client)
        assertTrue("frame must be presented", sink.frames.await(10, TimeUnit.SECONDS))
        client.stop()
        assertNull("stop() must end the session without a failure", session.endReason())
        assertTrue("the server must see the client disconnect", closedByClient.await(5, TimeUnit.SECONDS))
        server.verify()
        server.close()
    }
}
