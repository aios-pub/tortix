package dev.tortix.app.runtime

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * In-app desktop view: an [RfbClient] whose framebuffer is an Android [Bitmap].
 *
 * Connects to the Xvnc that tortix-init starts inside the userland (localhost
 * :1, SecurityTypes None) and requests the raw encoding with a 32bpp/depth-24
 * pixel format whose byte layout — R, G, B, pad — is the memory layout of
 * ARGB_8888, so every update is a straight memory copy. The protocol itself
 * lives in [RfbClient] (pure JVM, unit-tested against a scripted server).
 */
class VncClient(private val port: Int) : FrameSink {

    private val rfb = RfbClient(port, this)
    private val frameLock = Any()
    private var frameBuf: ByteBuffer? = null

    /** The current framebuffer; replaced on every (re)connect. Read from any thread. */
    @Volatile var frame: Bitmap? = null
        private set

    var onServerInit: ((width: Int, height: Int, name: String) -> Unit)? = null

    /** Called on the reader thread after every presented frame. The bitmap is
     *  always the same instance between [onServerInit]s — its pixels change in
     *  place, so consumers must redraw on every call (e.g. via a frame counter). */
    var onFrame: ((Bitmap) -> Unit)? = null
    var onClipboard: ((String) -> Unit)? = null

    init {
        rfb.onServerInit = { w, h, name -> onServerInit?.invoke(w, h, name) }
        rfb.onClipboard = { text -> onClipboard?.invoke(text) }
    }

    /** Blocks for the whole session; call from a worker thread. Returns null when
     *  [stop] ended the session cleanly, otherwise the failure reason. */
    fun start(): String? = rfb.start()

    fun stop() = rfb.stop()

    /** buttonMask: 1 left, 2 middle, 4 right, 8 wheel up, 16 wheel down.
     *  Safe to call from the main thread: [RfbClient] queues the message for its
     *  sender thread. */
    fun pointerEvent(x: Float, y: Float, buttonMask: Int) =
        rfb.pointerEvent(x.toInt(), y.toInt(), buttonMask)

    /** keysym: Latin-1 chars map to their code point; specials live in 0xFFxx. */
    fun keyEvent(keysym: Int, down: Boolean) = rfb.keyEvent(keysym, down)

    fun clientCutText(text: String) = rfb.clientCutText(text)

    companion object {
        /** Height of the viewer's bottom bar (VncScreen). The runtime sizes the
         *  Xvnc screen to "display minus this bar" so the desktop lands pixel for
         *  pixel in the area above it. Keep in sync with the bar in VncScreen. */
        const val BAR_HEIGHT_DP = 48
    }

    // ---- FrameSink: reader thread only --------------------------------------

    override fun reset(width: Int, height: Int) {
        synchronized(frameLock) {
            // Raw updates carry no alpha (the pad byte stays 0); the bitmap must
            // be marked opaque or every pixel renders transparent.
            frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                setHasAlpha(false)
            }
            frameBuf = ByteBuffer.allocateDirect(width * height * 4)
        }
    }

    override fun pixels(): ByteBuffer = frameBuf!!

    override fun present() {
        val bitmap = frame ?: return
        val buffer = frameBuf ?: return
        buffer.position(0)
        bitmap.copyPixelsFromBuffer(buffer)
        onFrame?.invoke(bitmap)
    }
}
