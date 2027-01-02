package dev.tortix.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.view.View
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.tortix.app.R
import dev.tortix.app.runtime.Keymap
import dev.tortix.app.runtime.VncClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** Fullscreen in-app desktop: the Xvnc inside the userland through [VncClient].
 *  Touch = mouse (tap = click, drag = left drag, long press = right click, two
 *  fingers = wheel), toggle-able IME bar = keyboard; a hardware/Bluetooth
 *  keyboard types straight into the desktop. */
@Composable
fun VncScreen(onExit: () -> Unit, diagnose: () -> String = { "" }) {
    val context = LocalContext.current
    val view = LocalView.current
    val activity = remember(context) { context.findActivity() }
    val haptics = LocalHapticFeedback.current
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    // Bumped on every frame. The bitmap is one instance whose pixels change in
    // place, so Compose sees "no change" unless a counter moves; the draw layer
    // reads it and redraws without recomposing.
    var frame by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }
    var gaveUp by remember { mutableStateOf(false) }
    var diag by remember { mutableStateOf("") }
    val viewSize = remember { mutableStateOf(IntSize.Zero) }
    var keyboardOn by remember { mutableStateOf(false) }
    var imeText by remember { mutableStateOf(TextFieldValue()) }
    var retryKey by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val client = remember { VncClient(5901) }
    val desktopFocus = remember { FocusRequester() }
    val hardwareKeys = remember { HardwareKeys(client::keyEvent) }

    // The desktop gets the whole display while the viewer is open: landscape
    // (either way round — a 16:10 desktop in portrait is a letterboxed strip)
    // and no system bars (swipe to peek). Both are restored on exit.
    DisposableEffect(activity) {
        val previousOrientation = activity?.requestedOrientation
        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, view) }
        val previousBehavior = controller?.systemBarsBehavior
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        // The keyboard field is a "password" field only to silence auto-correction
        // (see below); password managers must not offer to save what was typed.
        val previousAutofill = view.importantForAutofill
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        onDispose {
            view.importantForAutofill = previousAutofill
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (controller != null && previousBehavior != null) {
                controller.systemBarsBehavior = previousBehavior
            }
            if (activity != null && previousOrientation != null) {
                activity.requestedOrientation = previousOrientation
            }
        }
    }

    fun sendKey(keysym: Int) {
        client.keyEvent(keysym, true)
        client.keyEvent(keysym, false)
    }

    fun sendChar(codePoint: Int) {
        // A committed newline (some keyboards send it instead of an action) is Return.
        val keysym = if (codePoint == '\n'.code) 0xFF0D else Keymap.keysym(0, codePoint)
        if (keysym == 0) return
        client.keyEvent(keysym, true)
        client.keyEvent(keysym, false)
    }

    /** Forwards an edit of the IME field to the desktop as keys: one Backspace per
     *  code point of the old text that is gone, then the new suffix. The field keeps
     *  its text: emptied after every keystroke, the keyboard's backspace key had
     *  nothing to delete and never fired, and composing IMEs were reset mid-word. */
    fun sendEdit(before: String, after: String) {
        val old = before.codePoints().toArray()
        val fresh = after.codePoints().toArray()
        var common = 0
        while (common < old.size && common < fresh.size && old[common] == fresh[common]) common++
        repeat(old.size - common) { sendKey(0xFF08) }
        for (codePoint in fresh.copyOfRange(common, fresh.size)) sendChar(codePoint)
    }

    /** Return ends the line on the desktop and in the field: one command line per fill. */
    fun sendReturn() {
        sendKey(0xFF0D)
        imeText = TextFieldValue()
    }

    DisposableEffect(retryKey) {
        gaveUp = false
        bitmap = null
        status = context.getString(R.string.vnc_connecting)
        // The desktop took over from the retry notice: drop it, or it stays
        // burned over the live picture.
        client.onServerInit = { _, _, _ ->
            bitmap = client.frame
            status = null
            diag = ""
        }
        client.onFrame = { frame++ }
        val job = scope.launch(Dispatchers.IO) {
            // Xvnc listens only after proot, dbus and the desktop have booted —
            // easily a minute on a cold start, while a refused connect fails in
            // milliseconds. Retry for minutes instead of giving up mid-boot.
            var attempts = 0
            while (true) {
                val reason = client.start() // blocks; null = clean stop
                if (reason == null) break // stop() called (leaving the screen)
                attempts += 1
                status = if (attempts >= 200) {
                    context.getString(R.string.vnc_failed, "127.0.0.1/::1:5901", reason)
                } else {
                    context.getString(R.string.vnc_retrying, attempts, reason)
                }
                // Surface the automatic diagnostics after the first few failures —
                // no need to wait for the final give-up.
                if (attempts >= 2) diag = runCatching { diagnose() }.getOrDefault("")
                if (attempts >= 200) {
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

    // The system back gesture/button returns to the settings instead of leaving
    // the app (Linux keeps running either way).
    BackHandler(onBack = onExit)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // The desktop must not sit under a camera cutout; nothing happens on
            // devices without one (the inset is zero) or when the window already
            // avoids it.
            .displayCutoutPadding(),
    ) {
        // The desktop gets everything above the bar — the runtime sizes it to
        // exactly this area, so it lands pixel for pixel.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = VncClient.BAR_HEIGHT_DP.dp),
        ) {
            val bmp = bitmap
            if (bmp == null) {
                // Status text (connecting / failure + diagnostics) renders in the
                // overlay Column below; keep the placeholder silent to avoid two
                // overlapping texts.
                Spacer(Modifier.fillMaxSize())
            } else {
                val image = remember(bmp) { bmp.asImageBitmap() }
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { viewSize.value = it }
                        // The desktop reaches the screen edges: keep edge touches for
                        // its panels instead of letting the system claim back-gesture
                        // strips (the bar below has the way out).
                        .systemGestureExclusion()
                        // A hardware keyboard talks to the desktop. The surface has
                        // to take the focus for that: with nothing focusable, Compose
                        // focuses the first button on the first key press and Enter
                        // pressed "Back".
                        .focusRequester(desktopFocus)
                        .onKeyEvent { hardwareKeys.handle(it) }
                        .pointerInput(bmp) {
                            desktopGestures(
                                client = client,
                                bmp = bmp,
                                view = viewSize,
                                onFocus = { desktopFocus.requestFocus() },
                                onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                            )
                        }
                        .focusable(),
                ) {
                    frame // read in the draw phase: every presented frame invalidates the draw
                    val view = IntSize(size.width.roundToInt(), size.height.roundToInt())
                    val fit = fitRect(view, bmp.width, bmp.height)
                    drawImage(
                        image = image,
                        dstOffset = IntOffset(fit.left.roundToInt(), fit.top.roundToInt()),
                        dstSize = IntSize(fit.width, fit.height),
                        filterQuality = FilterQuality.Low,
                    )
                }
            }
            if (status != null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.align(Alignment.Center).padding(16.dp),
                ) {
                    Text(status!!, color = Color.White, style = MaterialTheme.typography.bodySmall)
                    if (gaveUp) {
                        BarButton(onClick = { retryKey++ }, modifier = Modifier.padding(top = 8.dp)) {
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
        // The bar floats at the bottom and rises above the soft keyboard. The desktop
        // keeps its size while typing (shrinking it instead made it tiny), so the
        // keyboard covers its lower part and the bar its very edge. Always exactly
        // BAR_HEIGHT_DP tall, keyboard row or not: the runtime reserves exactly this
        // much, so a taller bar would scale the desktop down instead.
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .imePadding()
                .fillMaxWidth()
                .height(VncClient.BAR_HEIGHT_DP.dp)
                .background(Color(0xFF121212))
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BarButton(onClick = onExit) { Text(stringResource(R.string.vnc_back)) }
            BarButton(onClick = { keyboardOn = !keyboardOn }) { Text(stringResource(R.string.vnc_keyboard)) }
            if (keyboardOn) {
                BarButton(onClick = { sendKey(0xFF1B) }) { Text("Esc") }
                BarButton(onClick = { sendKey(0xFF09) }) { Text("Tab") }
                BarButton(onClick = ::sendReturn) { Text("⏎") }
                // A plain BasicTextField in a pill: Material's OutlinedTextField is
                // 56dp tall and would grow the bar past the desktop's reserved space.
                BasicTextField(
                    value = imeText,
                    onValueChange = { value ->
                        sendEdit(imeText.text, value.text)
                        // A long session would otherwise fill the field without end;
                        // never mid-composition (that would reset the keyboard).
                        imeText = if (value.text.length > IME_FIELD_LIMIT && value.composition == null) {
                            TextFieldValue()
                        } else {
                            value
                        }
                    },
                    // Terminal commands and file names must arrive exactly as typed.
                    // Gboard ignores TYPE_TEXT_FLAG_NO_SUGGESTIONS (it still "corrects"
                    // `la` to `ls`), but leaves password fields alone; the field is not
                    // masked and the viewer opts out of autofill below.
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    // Not `singleLine`: Compose only asks the IME for no suggestions
                    // when it is not; maxLines keeps the field to one line all the same.
                    maxLines = 1,
                    keyboardActions = KeyboardActions(onDone = { sendReturn() }),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        // A hardware Return while the field has the focus: the field
                        // is one line and would only swallow the key.
                        .onKeyEvent { event ->
                            val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
                            if (enter && event.type == KeyEventType.KeyDown) {
                                sendReturn()
                            }
                            enter
                        }
                        .padding(vertical = 4.dp, horizontal = 4.dp)
                        .border(1.dp, Color(0xFFBDBDBD), CircleShape)
                        .background(Color(0xFF1E1E1E), CircleShape)
                        .padding(horizontal = 14.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                    cursorBrush = Brush.verticalGradient(listOf(Color.White, Color.White)),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            // The field shows what was sent since the last Return.
                            if (imeText.text.isEmpty()) {
                                Text(
                                    stringResource(R.string.vnc_type_hint),
                                    color = Color(0xFF9E9E9E),
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                )
                            }
                            inner()
                        }
                    },
                )
            }
        }
    }
}

/** Button for the viewer's dark chrome (bottom bar, retry overlay). Explicit
 *  light colours: the app theme is light, and its default button colours — dark
 *  text on a dark outline — turned into unreadable black boxes on the bar. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun BarButton(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        // Keys belong to the desktop (see HardwareKeys); a focused chrome button
        // would eat Enter/Space and Tab would wander through the bar.
        modifier = modifier.focusProperties { canFocus = false },
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
        border = BorderStroke(1.dp, Color(0xFFBDBDBD)),
        content = { content() },
    )
}

/** Code points the IME field keeps before it is emptied (never mid-composition). */
private const val IME_FIELD_LIMIT = 200

// ---- hardware keyboard → key events ------------------------------------------

/** Compose key events → desktop keys while the desktop surface has the focus.
 *  Xvnc does not repeat held keys on its own: the system's repeat events are
 *  forwarded as further presses. */
private class HardwareKeys(private val send: (keysym: Int, down: Boolean) -> Unit) {
    /** key code → keysym sent on its press, so the release matches even if the
     *  modifiers changed in between. */
    private val pressed = HashMap<Int, Int>()
    private var modifiers = emptyList<Int>()

    /** Returns whether the key was consumed (false: let the system handle it,
     *  e.g. volume keys). */
    fun handle(event: KeyEvent): Boolean {
        val native = event.nativeKeyEvent
        when (event.type) {
            KeyEventType.KeyDown -> {
                syncModifiers(native.metaState)
                val char = native.getUnicodeChar(native.metaState and BASE_CHAR_META.inv())
                val keysym = Keymap.keysym(native.keyCode, char)
                if (keysym == 0) return false
                pressed[native.keyCode] = keysym
                send(keysym, true)
                return true
            }
            KeyEventType.KeyUp -> {
                syncModifiers(native.metaState)
                val keysym = pressed.remove(native.keyCode) ?: return false
                send(keysym, false)
                return true
            }
            else -> return false
        }
    }

    private fun syncModifiers(metaState: Int) {
        val want = Keymap.MODIFIERS.filter { metaState and it.first != 0 }.map { it.second }
        for (keysym in modifiers - want.toSet()) send(keysym, false)
        for (keysym in want - modifiers.toSet()) send(keysym, true)
        modifiers = want
    }

    private companion object {
        /** Bits that turn a printable key into a control character or nothing:
         *  the base character is what the desktop keysym needs. */
        val BASE_CHAR_META = AndroidKeyEvent.META_CTRL_MASK or AndroidKeyEvent.META_META_MASK
    }
}

// ---- touch → mouse ----------------------------------------------------------

private const val BUTTON_LEFT = 1
private const val BUTTON_RIGHT = 4
private const val BUTTON_WHEEL_UP = 8
private const val BUTTON_WHEEL_DOWN = 16

/** Vertical finger travel per wheel notch. */
private const val SCROLL_STEP = 40f

/** Touch → mouse: tap = left click, drag = left drag, long press = right click
 *  (then right drag), two fingers = wheel in the natural direction. */
private suspend fun PointerInputScope.desktopGestures(
    client: VncClient,
    bmp: Bitmap,
    view: State<IntSize>,
    onFocus: () -> Unit,
    onLongPress: () -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        // Keyboard focus follows the finger, e.g. back from the IME text field.
        onFocus()
        var pos = framebufferPoint(down.position, bmp, view.value)
        val start = down.position
        val longPressAt = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
        val slop = viewConfiguration.touchSlop
        var lastUptime = down.uptimeMillis
        var leftDown = false
        var rightDown = false
        var scroll = false
        var scrollAcc = 0f
        while (true) {
            // Until the gesture has become a drag, a scroll or a long press, every
            // wait is bounded by the long-press timeout: a perfectly still finger
            // produces no pointer events at all.
            val event = if (leftDown || rightDown || scroll) {
                awaitPointerEvent()
            } else {
                val wait = longPressAt - lastUptime
                if (wait <= 0L) null else withTimeoutOrNull(wait) { awaitPointerEvent() }
            }
            if (event == null) {
                rightDown = true
                client.pointerEvent(pos.x, pos.y, BUTTON_RIGHT)
                onLongPress()
                continue
            }
            event.changes.forEach { it.consume() }
            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
            pos = framebufferPoint(change.position, bmp, view.value)
            if (event.changes.count { it.pressed } >= 2) {
                if (!scroll) {
                    scroll = true
                    scrollAcc = 0f
                    // A second finger turns a drag into a scroll: let go of the button.
                    if (leftDown) client.pointerEvent(pos.x, pos.y, 0)
                    leftDown = false
                }
            }
            if (scroll) {
                scrollAcc += change.position.y - change.previousPosition.y
                while (abs(scrollAcc) >= SCROLL_STEP) {
                    // Natural direction: the content follows the fingers.
                    val wheel = if (scrollAcc > 0) BUTTON_WHEEL_UP else BUTTON_WHEEL_DOWN
                    client.pointerEvent(pos.x, pos.y, wheel)
                    client.pointerEvent(pos.x, pos.y, 0)
                    scrollAcc -= sign(scrollAcc) * SCROLL_STEP
                }
            } else {
                val dx = change.position.x - start.x
                val dy = change.position.y - start.y
                if (!leftDown && !rightDown && dx * dx + dy * dy > slop * slop) leftDown = true
                if (leftDown || rightDown) {
                    client.pointerEvent(pos.x, pos.y, if (leftDown) BUTTON_LEFT else BUTTON_RIGHT)
                }
            }
            lastUptime = change.uptimeMillis
            if (!change.pressed) break
        }
        // A tap never pressed anything: send its click. Then never leave a button
        // down — a stuck button drags the desktop around long after the finger left.
        if (!leftDown && !rightDown && !scroll) client.pointerEvent(pos.x, pos.y, BUTTON_LEFT)
        client.pointerEvent(pos.x, pos.y, 0)
    }
}

/** How a [bmpW]x[bmpH] desktop is laid out inside [view] (ContentScale.Fit). */
private class FitRect(val scale: Float, val left: Float, val top: Float, val width: Int, val height: Int)

private fun fitRect(view: IntSize, bmpW: Int, bmpH: Int): FitRect {
    val scale = when {
        view.width == 0 || view.height == 0 || bmpW == 0 || bmpH == 0 -> 0f
        else -> minOf(view.width.toFloat() / bmpW, view.height.toFloat() / bmpH)
    }
    val width = (bmpW * scale).roundToInt()
    val height = (bmpH * scale).roundToInt()
    return FitRect(scale, (view.width - width) / 2f, (view.height - height) / 2f, width, height)
}

/** Viewer coordinates → desktop coordinates, clamped to the framebuffer. */
private fun framebufferPoint(pos: Offset, bmp: Bitmap, view: IntSize): Offset {
    val fit = fitRect(view, bmp.width, bmp.height)
    if (fit.scale <= 0f) return Offset.Zero
    val x = ((pos.x - fit.left) / fit.scale).roundToInt().coerceIn(0, bmp.width - 1)
    val y = ((pos.y - fit.top) / fit.scale).roundToInt().coerceIn(0, bmp.height - 1)
    return Offset(x.toFloat(), y.toFloat())
}

private fun Context.findActivity(): Activity? {
    var ctx: Context = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        val base = ctx.baseContext
        if (base === ctx) break
        ctx = base
    }
    return null
}
