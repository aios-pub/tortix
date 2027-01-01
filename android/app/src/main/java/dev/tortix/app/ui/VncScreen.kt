package dev.tortix.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.tortix.app.R
import dev.tortix.app.runtime.VncClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Fullscreen in-app desktop: a VNC client rendering the Xvnc that runs inside
 *  the userland. Touch = mouse (drag = move, long-press = right click,
 *  two-finger drag = scroll), toggle-able IME bar = keyboard. */
@Composable
fun VncScreen(onExit: () -> Unit, diagnose: () -> String = { "" }) {
    val context = LocalContext.current
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var gaveUp by remember { mutableStateOf(false) }
    var diag by remember { mutableStateOf("") }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var keyboardOn by remember { mutableStateOf(false) }
    var imeText by remember { mutableStateOf("") }
    var retryKey by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val client = remember { VncClient("127.0.0.1", 5901) }

    fun sendText(t: String) {
        for (c in t) {
            client.keyEvent(c.code, true)
            client.keyEvent(c.code, false)
        }
    }
    fun sendKey(keysym: Int) {
        client.keyEvent(keysym, true)
        client.keyEvent(keysym, false)
    }

    DisposableEffect(retryKey) {
        gaveUp = false
        bitmap = null
        status = context.getString(R.string.vnc_connecting)
        client.onFrame = { bmp -> bitmap = bmp }
        client.onServerInit = { _, _, _ -> status = null }
        val job = scope.launch(Dispatchers.IO) {
            // Xvnc and the desktop services come up one after another, so the first
            // connect can land before the server listens: retry for a while, then
            // give up with a manual retry button instead of a dead screen.
            var attempts = 0
            while (true) {
                val reason = client.start() // blocks; null = clean stop
                if (reason == null) break   // stop() called (leaving the screen)
                attempts += 1
                status = if (attempts >= 20) {
                    context.getString(R.string.vnc_failed, "127.0.0.1:5901", reason)
                } else {
                    context.getString(R.string.vnc_retrying, attempts, reason)
                }
                // Surface the automatic diagnostics after the first few failures —
                // no need to wait for the final give-up.
                if (attempts >= 2) diag = runCatching { diagnose() }.getOrDefault("")
                if (attempts >= 20) {
                    gaveUp = true
                    break
                }
                delay(1500)
            }
        }
        onDispose {
            client.stop()
            job.cancel()
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val bmp = bitmap
            if (bmp == null) {
                // Status text (connecting / failure + diagnostics) renders in the
                // overlay Column below; keep the placeholder silent to avoid two
                // overlapping texts.
                Spacer(Modifier.fillMaxSize())
            } else {
                Image(
                    painter = BitmapPainter(bmp.asImageBitmap()),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { viewSize = it }
                        .pointerInput(bmp) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                var pos = mapToFramebuffer(down.position, bmp, viewSize)
                                client.pointerEvent(pos.x, pos.y, 1)
                                var moved = false
                                var rightSent = false
                                var scrollSent = 0
                                val startAt = System.currentTimeMillis()
                                val start = down.position
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull() ?: break
                                    if (event.changes.size >= 2) {
                                        // two-finger vertical drag = scroll wheel
                                        pos = mapToFramebuffer(change.position, bmp, viewSize)
                                        val dy = (change.position.y - change.previousPosition.y).toInt()
                                        scrollSent += dy
                                        if (abs(scrollSent) >= 40) {
                                            val button = if (scrollSent > 0) 16 else 8
                                            client.pointerEvent(pos.x, pos.y, button)
                                            client.pointerEvent(pos.x, pos.y, 0)
                                            scrollSent = 0
                                        }
                                        moved = true
                                    } else {
                                        pos = mapToFramebuffer(change.position, bmp, viewSize)
                                        client.pointerEvent(pos.x, pos.y, 1)
                                        val dx = change.position.x - change.previousPosition.x
                                        val dy2 = change.position.y - change.previousPosition.y
                                        if (dx * dx + dy2 * dy2 > 4f) moved = true
                                    }
                                    change.consume()
                                    if (!change.pressed) break
                                    if (!moved && !rightSent && System.currentTimeMillis() - startAt > 400) {
                                        // long-press without moving = right click
                                        client.pointerEvent(pos.x, pos.y, 0)
                                        client.pointerEvent(pos.x, pos.y, 4)
                                        rightSent = true
                                    }
                                }
                                if (!rightSent) client.pointerEvent(pos.x, pos.y, 0)
                            }
                        }
                )
            }
            if (status != null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.align(Alignment.Center).padding(16.dp),
                ) {
                    Text(status!!, color = Color.White, style = MaterialTheme.typography.bodySmall)
                    if (gaveUp) {
                        OutlinedButton(onClick = { retryKey++ }, modifier = Modifier.padding(top = 8.dp)) {
                            Text(stringResource(R.string.vnc_retry))
                        }
                        Text(
                            stringResource(R.string.vnc_failed_hint),
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    if (diag.isNotBlank()) {
                        Text(
                            diag,
                            color = Color(0xFFCCCCCC),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().background(Color(0xFF121212)).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(onClick = onExit) { Text(stringResource(R.string.vnc_back)) }
            OutlinedButton(onClick = { keyboardOn = !keyboardOn }) { Text(stringResource(R.string.vnc_keyboard)) }
            if (keyboardOn) {
                OutlinedButton(onClick = { sendKey(0xFF1B) }) { Text("Esc") }
                OutlinedButton(onClick = { sendKey(0xFF09) }) { Text("Tab") }
                OutlinedButton(onClick = { sendKey(0xFF0D) }) { Text("⏎") }
                OutlinedTextField(
                    value = imeText,
                    onValueChange = { v ->
                        if (v.length > imeText.length) sendText(v.substring(imeText.length))
                        else if (v.length < imeText.length) repeat(imeText.length - v.length) { sendKey(0xFF08) }
                        imeText = ""
                    },
                    modifier = Modifier.weight(1f).height(52.dp),
                    placeholder = { Text(stringResource(R.string.vnc_type_hint)) },
                    singleLine = true,
                )
            }
        }
    }
}

/** ContentScale.Fit mapping between view and framebuffer coordinates. */
private fun mapToFramebuffer(pos: Offset, bmp: Bitmap, view: IntSize): Offset {
    val scale = minOf(view.width.toFloat() / bmp.width, view.height.toFloat() / bmp.height)
    val dx = (view.width - bmp.width * scale) / 2f
    val dy = (view.height - bmp.height * scale) / 2f
    val x = ((pos.x - dx) / scale).toInt().coerceIn(0, bmp.width - 1)
    val y = ((pos.y - dy) / scale).toInt().coerceIn(0, bmp.height - 1)
    return Offset(x.toFloat(), y.toFloat())
}
