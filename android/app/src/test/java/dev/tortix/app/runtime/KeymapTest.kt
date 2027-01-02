package dev.tortix.app.runtime

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

/** Hardware keyboard → keysym. The KEYCODE_* constants are compile-time ints, so
 *  this runs on the plain JVM. */
class KeymapTest {

    @Test
    fun printableKeysAreTheirCodePoint() {
        assertEquals(0x61, Keymap.keysym(KeyEvent.KEYCODE_A, 'a'.code))
        assertEquals(0x41, Keymap.keysym(KeyEvent.KEYCODE_A, 'A'.code)) // with Shift held
        assertEquals(0x20, Keymap.keysym(KeyEvent.KEYCODE_SPACE, ' '.code))
        assertEquals(0x2F, Keymap.keysym(KeyEvent.KEYCODE_SLASH, '/'.code))
        assertEquals(0x30, Keymap.keysym(KeyEvent.KEYCODE_NUMPAD_0, '0'.code))
        // Beyond Latin-1: the Unicode keysym encoding (U+4E2D "中").
        assertEquals(0x01004E2D, Keymap.keysym(0, 0x4E2D))
    }

    @Test
    fun controlKeysUseTheirKeysymsNotTheirCharacters() {
        assertEquals(0xFF0D, Keymap.keysym(KeyEvent.KEYCODE_ENTER, 0x0A))
        assertEquals(0xFF08, Keymap.keysym(KeyEvent.KEYCODE_DEL, 0x08))
        assertEquals(0xFF09, Keymap.keysym(KeyEvent.KEYCODE_TAB, 0x09))
        assertEquals(0xFF1B, Keymap.keysym(KeyEvent.KEYCODE_ESCAPE, 0x1B))
        assertEquals(0xFFFF, Keymap.keysym(KeyEvent.KEYCODE_FORWARD_DEL, 0x7F))
    }

    @Test
    fun navigationAndFunctionKeys() {
        assertEquals(0xFF51, Keymap.keysym(KeyEvent.KEYCODE_DPAD_LEFT, 0))
        assertEquals(0xFF52, Keymap.keysym(KeyEvent.KEYCODE_DPAD_UP, 0))
        assertEquals(0xFF50, Keymap.keysym(KeyEvent.KEYCODE_MOVE_HOME, 0))
        assertEquals(0xFF56, Keymap.keysym(KeyEvent.KEYCODE_PAGE_DOWN, 0))
        assertEquals(0xFFBE, Keymap.keysym(KeyEvent.KEYCODE_F1, 0))
        assertEquals(0xFFC9, Keymap.keysym(KeyEvent.KEYCODE_F12, 0))
        assertEquals(0xFFE5, Keymap.keysym(KeyEvent.KEYCODE_CAPS_LOCK, 0))
    }

    @Test
    fun keysWithoutAMeaningOnTheDesktopAreDropped() {
        // Modifiers travel in the meta state instead (Keymap.MODIFIERS).
        assertEquals(0, Keymap.keysym(KeyEvent.KEYCODE_SHIFT_LEFT, 0))
        assertEquals(0, Keymap.keysym(KeyEvent.KEYCODE_CTRL_LEFT, 0))
        // A dead key: the combining-accent flag makes the char negative.
        assertEquals(0, Keymap.keysym(KeyEvent.KEYCODE_E, 0x80000000.toInt() or 0x301))
        assertEquals(0, Keymap.keysym(KeyEvent.KEYCODE_VOLUME_UP, 0))
        assertEquals(0, Keymap.keysym(0, 0x110000))
    }

    @Test
    fun everyBitOfAModifierKeySelectsTheSameKeysym() {
        // Left and right halves of each mask must resolve to one keysym.
        for ((keysym, states) in listOf(
            0xFFE1 to listOf(KeyEvent.META_SHIFT_ON, KeyEvent.META_SHIFT_LEFT_ON, KeyEvent.META_SHIFT_RIGHT_ON),
            0xFFE3 to listOf(KeyEvent.META_CTRL_ON, KeyEvent.META_CTRL_LEFT_ON, KeyEvent.META_CTRL_RIGHT_ON),
            0xFFE9 to listOf(KeyEvent.META_ALT_ON, KeyEvent.META_ALT_LEFT_ON, KeyEvent.META_ALT_RIGHT_ON),
            0xFFEB to listOf(KeyEvent.META_META_ON, KeyEvent.META_META_LEFT_ON, KeyEvent.META_META_RIGHT_ON),
        )) {
            for (state in states) {
                val hit = Keymap.MODIFIERS.filter { state and it.first != 0 }
                assertEquals(listOf(keysym), hit.map { it.second })
            }
        }
        // No key selects two modifiers, and no modifier answers to another's bits.
        for ((mask, _) in Keymap.MODIFIERS) {
            assertEquals(1, Keymap.MODIFIERS.count { mask and it.first != 0 })
        }
        // The masks are disjoint: one meta state can never be read as two modifiers.
        val masks = Keymap.MODIFIERS.map { it.first }
        for (a in masks) for (b in masks) {
            if (a != b) assertEquals(0, a and b)
        }
    }
}
