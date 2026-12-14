package app.tekit.daemon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [keyBitmapListsF5] is the one part of [InputKeys] a unit test can pin: the rest walks
 * `/proc/bus/input/devices` and opens a device node.
 *
 * The kernel prints the key set as space-separated words, highest word first, so the joined hex
 * string is big-endian and `KEY_F5` (63) is the top bit of the rightmost 16 hex digits.
 */
class InputKeysTest {
    @Test
    fun `bit 63 of the rightmost word lists KEY_F5`() {
        assertTrue(keyBitmapListsF5("0000000000000000 8000000000000000"))
    }

    @Test
    fun `a different top bit of the rightmost word does not list KEY_F5`() {
        assertFalse(keyBitmapListsF5("0000000000000000 4000000000000000"))
    }

    @Test
    fun `a single word bitmap is read at the same position`() {
        assertTrue(keyBitmapListsF5("8000000000000000"))
        assertFalse(keyBitmapListsF5("0000000000000001"))
    }

    @Test
    fun `a bitmap shorter than one word lists nothing`() {
        assertFalse(keyBitmapListsF5(""))
        assertFalse(keyBitmapListsF5("   "))
        assertFalse(keyBitmapListsF5("ffff"))
    }

    @Test
    fun `extra whitespace does not shift the bit position`() {
        assertTrue(keyBitmapListsF5("  0000000000000000   8000000000000000  "))
    }
}
