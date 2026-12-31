package app.tekit.daemon

import app.tekit.protocol.HydrationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActionKeyDispatcherTest {
    private val dispatcher = ActionKeyDispatcher()

    @Test fun singleShortPressWaitsForTheWholeWindow() {
        press(0, down = true)
        assertNull(press(50, down = false))
        assertNull(dispatcher.onTimeout(300))
        assertEquals(ActionKeyGesture.SHORT, dispatcher.onTimeout(301))
        assertNull(dispatcher.onTimeout(500))
    }

    @Test fun aHoldInsideAMultiPressSequenceDoesNotRequestTeardown() {
        press(0, down = true)
        press(60, down = false)
        press(310, down = true)
        assertNull(dispatcher.onTimeout(311))
        assertNull(press(15_310, down = false))
        press(15_550, down = true)
        assertNull(press(15_600, down = false))
        assertNull(dispatcher.onTimeout(15_851))
    }

    @Test fun threeShortPressesToggleHydrationAfterTheQuietWindow() {
        tap(0)
        tap(300)
        tap(600)
        assertNull(dispatcher.onTimeout(900))
        assertEquals(ActionKeyGesture.TOGGLE_HYDRATION, dispatcher.onTimeout(901))
        assertNull(dispatcher.onTimeout(1_000))
    }

    @Test fun twoShortPressesDoNotTriggerAnAction() {
        tap(0)
        tap(150)
        assertNull(dispatcher.onTimeout(451))
    }

    @Test fun fourShortPressesDoNotTriggerAnAction() {
        tap(0)
        tap(150)
        tap(300)
        tap(450)
        assertNull(dispatcher.onTimeout(751))
    }

    @Test fun separateInputDevicesDoNotFormAHydrationGesture() {
        tap(0)
        tap(150, deviceId = 5)
        tap(300)
        assertNull(dispatcher.onTimeout(601))
    }

    @Test fun aHoldFromFiveSecondsUpToTeardownDoesNotTriggerAnAction() {
        press(0, down = true)
        assertNull(dispatcher.onTimeout(5_000))
        assertNull(press(5_000, down = false))
        assertNull(press(5_001, down = false))
        assertNull(dispatcher.onTimeout(6_000))
    }

    @Test fun teardownFiresOnReleaseAtFifteenSeconds() {
        press(0, down = true)
        assertNull(dispatcher.onTimeout(5_000))
        assertNull(dispatcher.onTimeout(15_000))
        assertEquals(ActionKeyGesture.TEARDOWN, press(15_000, down = false))
        assertNull(press(15_001, down = false))
        assertNull(dispatcher.onTimeout(16_000))
    }

    @Test fun releaseBeforeTeardownThresholdDoesNotTriggerAnActionWhenReceiptWasDelayed() {
        press(0, down = true)
        assertNull(dispatcher.onEvent(ActionKeyEvent(14_999, 4, false), receivedAt = 15_010))
        assertNull(dispatcher.onTimeout(15_261))
    }

    @Test fun hydrationStateSelectsWhichActionEachGestureCanRun() {
        val gestures = ActionKeyGesture.entries
        assertEquals(
            listOf(ActionKeyAction.TOGGLE_DOCK, ActionKeyAction.DEHYDRATE, ActionKeyAction.TEARDOWN),
            gestures.map { it.actionIn(HydrationState.HYDRATED) },
        )
        assertEquals(
            listOf(null, ActionKeyAction.HYDRATE, null),
            gestures.map { it.actionIn(HydrationState.NOT_HYDRATED) },
        )
        for (gesture in gestures) {
            assertNull(gesture.actionIn(HydrationState.APP_READY))
        }
    }

    @Test fun teardownRequiresFifteenSecondsOfUptime() {
        press(0, down = true)
        assertNull(dispatcher.onEvent(ActionKeyEvent(15_000, 4, false), receivedAt = 14_999))
        assertNull(dispatcher.onTimeout(15_251))
    }

    @Test fun releaseBeforeThresholdIsShortEvenWhenReceiptWasDelayed() {
        press(0, down = true)
        assertNull(dispatcher.onEvent(ActionKeyEvent(4_999, 4, false), receivedAt = 5_010))
        assertEquals(ActionKeyGesture.SHORT, dispatcher.onTimeout(5_261))
    }

    @Test fun wallClockJumpCannotTurnAShortPressIntoALongPress() {
        press(0, down = true)
        assertNull(dispatcher.onEvent(ActionKeyEvent(10_100, 4, false), receivedAt = 100))
        assertNull(dispatcher.onTimeout(351))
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
        assertNull(dispatcher.onTimeout(301))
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

    private fun tap(timeMs: Long, deviceId: Int = 4) {
        assertNull(dispatcher.onEvent(ActionKeyEvent(timeMs, deviceId, true), timeMs))
        assertNull(dispatcher.onEvent(ActionKeyEvent(timeMs + 50, deviceId, false), timeMs + 50))
    }
}
