package dev.tortix.app.runtime

import android.view.KeyEvent

/** Hardware/Bluetooth keyboard → X keysyms. Modifier keys are not keys here: their
 *  state is read from the event's meta bits (see [MODIFIERS]), which also covers
 *  synthetic input that reports Shift only on the shifted key. */
internal object Keymap {

    /** Meta bits (KeyEvent.META_*) → the keysym held on the desktop while they
     *  are set. Order = press order. */
    val MODIFIERS: List<Pair<Int, Int>> = listOf(
        KeyEvent.META_SHIFT_MASK to 0xFFE1, // Shift_L
        KeyEvent.META_CTRL_MASK to 0xFFE3, // Control_L
        KeyEvent.META_ALT_MASK to 0xFFE9, // Alt_L
        KeyEvent.META_META_MASK to 0xFFEB, // Super_L
    )

    private val special: Map<Int, Int> = buildMap {
        fun key(code: Int, keysym: Int) {
            put(code, keysym)
        }
        // Control keys whose character (0x0A, 0x08, 0x09, 0x1B…) is not its keysym.
        key(KeyEvent.KEYCODE_ESCAPE, 0xFF1B)
        key(KeyEvent.KEYCODE_TAB, 0xFF09)
        key(KeyEvent.KEYCODE_ENTER, 0xFF0D)
        key(KeyEvent.KEYCODE_NUMPAD_ENTER, 0xFF0D)
        key(KeyEvent.KEYCODE_DPAD_CENTER, 0xFF0D)
        key(KeyEvent.KEYCODE_DEL, 0xFF08)
        key(KeyEvent.KEYCODE_FORWARD_DEL, 0xFFFF)
        key(KeyEvent.KEYCODE_INSERT, 0xFF63)
        key(KeyEvent.KEYCODE_MOVE_HOME, 0xFF50)
        key(KeyEvent.KEYCODE_MOVE_END, 0xFF57)
        key(KeyEvent.KEYCODE_PAGE_UP, 0xFF55)
        key(KeyEvent.KEYCODE_PAGE_DOWN, 0xFF56)
        key(KeyEvent.KEYCODE_DPAD_LEFT, 0xFF51)
        key(KeyEvent.KEYCODE_DPAD_UP, 0xFF52)
        key(KeyEvent.KEYCODE_DPAD_RIGHT, 0xFF53)
        key(KeyEvent.KEYCODE_DPAD_DOWN, 0xFF54)
        for (f in 0 until 12) key(KeyEvent.KEYCODE_F1 + f, 0xFFBE + f)
        key(KeyEvent.KEYCODE_CAPS_LOCK, 0xFFE5)
        key(KeyEvent.KEYCODE_NUM_LOCK, 0xFF7F)
        key(KeyEvent.KEYCODE_SCROLL_LOCK, 0xFF14)
        key(KeyEvent.KEYCODE_SYSRQ, 0xFF15)
        key(KeyEvent.KEYCODE_BREAK, 0xFF6B)
    }

    /** Keysym for a pressed key, or 0 when it has no meaning on the desktop
     *  (modifier keys alone, dead keys, volume…). [char] is the key's base
     *  character — `getUnicodeChar()` with Ctrl and Meta cleared, which turn
     *  printable keys into control characters. Everything printable maps to its
     *  code point (Latin-1 keysyms directly, the rest as 0x0100_0000 + code point),
     *  so the desktop needs no matching keyboard layout. */
    fun keysym(keyCode: Int, char: Int): Int {
        special[keyCode]?.let { return it }
        // < 0x20 (and the negative combining-accent flag): nothing to type.
        if (char <= 0x1F || char == 0x7F) return 0
        return when {
            char <= 0xFF -> char
            char <= 0x10FFFF -> 0x01000000 or char
            else -> 0
        }
    }
}
