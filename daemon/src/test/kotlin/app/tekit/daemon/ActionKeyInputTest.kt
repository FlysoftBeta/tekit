package app.tekit.daemon

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActionKeyInputTest {
    @Test fun discovers64BitKeyBitmapFromTheLowWord() {
        val devices = """
            N: Name="Touchscreen"
            H: Handlers=event1
            B: KEY=8000000000000000 0

            N: Name="Buttons"
            H: Handlers=kbd event5
            B: KEY=1 8000000000000000

            N: Name="Keyboard"
            H: Handlers=sysrq kbd event9 mouse0
            B: KEY=ffffffffffffffff
        """.trimIndent()
        assertEquals(listOf("/dev/input/event5", "/dev/input/event9"), actionKeyInputNodes(devices, 64))
    }

    @Test fun discovers32BitKeyBitmapFromTheSecondLowWord() {
        val devices = """
            H: Handlers=event2
            B: KEY=80000000

            H: Handlers=kbd event6
            B: KEY=4 80000000 0
        """.trimIndent()
        assertEquals(listOf("/dev/input/event6"), actionKeyInputNodes(devices, 32))
    }

    @Test fun readsKeyEdgesFromBothNativeEventSizes() {
        assertEquals(ActionKeyEvent(1_798_301_350_837L, 4, true), decodeActionKeyInput(event(24, 1, 63, 1), 4))
        assertEquals(ActionKeyEvent(1_798_301_350_837L, 5, false), decodeActionKeyInput(event(16, 1, 63, 0), 5))
        assertNull(decodeActionKeyInput(event(24, 1, 63, 2), 4))
        assertNull(decodeActionKeyInput(event(24, 1, 64, 1), 4))
        assertNull(decodeActionKeyInput(event(24, 0, 0, 0), 4))
    }

    @Test(expected = IOException::class)
    fun lostEvdevEventsInvalidateTheSource() {
        decodeActionKeyInput(event(24, 0, 3, 0), 4)
    }

    private fun event(size: Int, type: Int, code: Int, value: Int): ByteBuffer =
        ByteBuffer.allocate(size).order(ByteOrder.nativeOrder()).apply {
            if (size == 24) {
                putLong(1_798_301_350L)
                putLong(837_573L)
            } else {
                putInt(1_798_301_350)
                putInt(837_573)
            }
            putShort(type.toShort())
            putShort(code.toShort())
            putInt(value)
        }
}
