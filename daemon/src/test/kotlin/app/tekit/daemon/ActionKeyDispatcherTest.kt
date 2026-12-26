package app.tekit.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActionKeyDispatcherTest {
    private val dispatcher = ActionKeyDispatcher()

    @Test fun singleShortPressWaitsForTheWholeWindow() {
        press(0, down = true)
        assertNull(press(50, down = false))
        assertNull(dispatcher.onTimeout(450))
        assertEquals(ActionKeyGesture.SHORT, dispatcher.onTimeout(451))
        assertNull(dispatcher.onTimeout(500))
    }

    @Test fun aSecondDownAt400MsCancelsSinglePressAndSuppressesTheEntireSequence() {
        press(0, down = true)
        press(60, down = false)
        press(460, down = true)
        assertNull(dispatcher.onTimeout(461))
        assertNull(press(10_460, down = false))
        press(10_700, down = true)
        assertNull(press(10_750, down = false))
        assertNull(dispatcher.onTimeout(11_151))
    }

    @Test fun longPressFiresOnlyOnReleaseAtTheThreshold() {
        press(0, down = true)
        assertNull(dispatcher.onTimeout(10_000))
        assertEquals(ActionKeyGesture.LONG, press(10_000, down = false))
        assertNull(press(10_001, down = false))
        assertNull(dispatcher.onTimeout(11_000))
    }

    @Test fun releaseBeforeThresholdIsShortEvenWhenReceiptWasDelayed() {
        press(0, down = true)
        assertNull(dispatcher.onEvent(ActionKeyEvent(9_999, 4, false), receivedAt = 10_010))
        assertEquals(ActionKeyGesture.SHORT, dispatcher.onTimeout(10_411))
    }

    @Test fun wallClockJumpCannotTurnAShortPressIntoALongPress() {
        press(0, down = true)
        assertNull(dispatcher.onEvent(ActionKeyEvent(10_100, 4, false), receivedAt = 100))
        assertNull(dispatcher.onTimeout(501))
    }

    @Test fun unrelatedReleaseAndStreamRestartCannotFinishAHold() {
        press(0, down = true)
        assertNull(dispatcher.onEvent(ActionKeyEvent(10_000, 9, false), receivedAt = 10_000))
        dispatcher.reset()
        assertNull(press(10_001, down = false))
        assertNull(dispatcher.onTimeout(11_000))
    }

    @Test fun streamRestartCancelsPendingShortPress() {
        press(0, down = true)
        press(50, down = false)
        dispatcher.reset()
        assertNull(dispatcher.onTimeout(451))
    }

    @Test fun parserMatchesRawActionKeyEdgesOnly() {
        val prefix = "1780000000.123456  1000  1132  1450 V InputReader: processEventsLocked: "
        val down = prefix + "type=1 deviceId=4 code=63 value=1 when=0"
        assertEquals(ActionKeyEvent(1_780_000_000_123L, 4, true), ActionKeyEvent.parse(down))
        assertEquals(ActionKeyEvent(1_780_000_000_123L, 4, false), ActionKeyEvent.parse(down.replace("value=1", "value=0")))
        assertNull(ActionKeyEvent.parse(down.replace("value=1", "value=2")))
        assertNull(ActionKeyEvent.parse(down.replace("code=63", "code=630")))
        assertNull(ActionKeyEvent.parse(down.replace("type=1", "type=3")))
        assertNull(ActionKeyEvent.parse(down.replace("InputReader", "OtherTag")))
    }

    @Test fun parserAcceptsTheDevicesDebugLogsAndRequiresTheSystemUid() {
        val down = "         1798301350.837573  1000  3567  3918 D InputReader: " +
            "processEventsLocked: type=1 Count=2 code=63 value=1 deviceId=5"
        val up = "         1798301351.005615  1000  3567  3918 D InputReader: " +
            "processEventsLocked: type=1 Count=2 code=63 value=0 deviceId=5"
        assertEquals(ActionKeyEvent(1_798_301_350_837L, 5, true), ActionKeyEvent.parse(down))
        assertEquals(ActionKeyEvent(1_798_301_351_005L, 5, false), ActionKeyEvent.parse(up))
        assertNull(ActionKeyEvent.parse(down.replace("  1000  ", "  2000  ")))
        assertNull(ActionKeyEvent.parse(down.replace("  1000  ", "  10000  ")))
        assertNull(ActionKeyEvent.parse(down.replace("  1000  ", "  ")))
    }

    private fun press(timeMs: Long, down: Boolean): ActionKeyGesture? =
        dispatcher.onEvent(ActionKeyEvent(timeMs, 4, down), timeMs)
}
