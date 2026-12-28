package app.tekit.daemon

import app.tekit.protocol.Endpoints
import app.tekit.protocol.HydrationState

internal enum class ActionKeyGesture {
    SHORT, TOGGLE_HYDRATION, TEARDOWN;

    fun actionIn(state: HydrationState): ActionKeyAction? = when (state) {
        HydrationState.HYDRATED -> when (this) {
            SHORT -> ActionKeyAction.TOGGLE_DOCK
            TOGGLE_HYDRATION -> ActionKeyAction.DEHYDRATE
            TEARDOWN -> ActionKeyAction.TEARDOWN
        }
        HydrationState.DEHYDRATED -> ActionKeyAction.HYDRATE.takeIf { this == TOGGLE_HYDRATION }
        HydrationState.HYDRATING, HydrationState.DEHYDRATING -> null
    }
}

internal enum class ActionKeyAction { TOGGLE_DOCK, DEHYDRATE, HYDRATE, TEARDOWN }

internal data class ActionKeyEvent(val timeMs: Long, val deviceId: Int?, val down: Boolean) {
    companion object {
        private val line = Regex(
            """^\s*(\d+)\.(\d{6})\s+${Endpoints.SYSTEM_UID}\s+\d+\s+\d+\s+[DV]\s+InputReader:\s+processEventsLocked:\s+(.+)$""",
        )
        private val type = Regex("""(?:^|[\s,])type=(\d+)(?=[\s,]|$)""")
        private val code = Regex("""(?:^|[\s,])code=(\d+)(?=[\s,]|$)""")
        private val value = Regex("""(?:^|[\s,])value=([01])(?=[\s,]|$)""")
        private val device = Regex("""(?:^|[\s,])(?:deviceId|device)=(-?\d+)(?=[\s,]|$)""")

        fun parse(text: String): ActionKeyEvent? {
            val match = line.matchEntire(text) ?: return null
            val fields = match.groupValues[3]
            if (type.find(fields)?.groupValues?.get(1) != "1" ||
                code.find(fields)?.groupValues?.get(1) != "63"
            ) return null
            val down = value.find(fields)?.groupValues?.get(1) ?: return null
            val seconds = match.groupValues[1].toLongOrNull() ?: return null
            val millis = match.groupValues[2].take(3).toLong()
            val deviceId = device.find(fields)?.groupValues?.get(1)?.toIntOrNull()
            return ActionKeyEvent(seconds * 1_000 + millis, deviceId, down == "1")
        }
    }
}

/** A press sequence ends when all keys are up and the gap between presses has elapsed. */
internal class ActionKeyDispatcher {
    private data class Press(val loggedAt: Long, val receivedAt: Long)

    private val pressed = mutableMapOf<Int?, Press>()
    private var multiple = false
    private var lastReleaseMs: Long? = null
    private var quietUntil: Long? = null
    var shortPressDeadline: Long? = null
        private set

    fun onEvent(event: ActionKeyEvent, receivedAt: Long): ActionKeyGesture? {
        if (event.down) {
            val withinSequence = lastReleaseMs?.let { event.timeMs - it in 0..MULTI_PRESS_MS } == true ||
                quietUntil?.let { receivedAt <= it } == true
            multiple = pressed.isNotEmpty() || withinSequence
            pressed.putIfAbsent(event.deviceId, Press(event.timeMs, receivedAt))
            shortPressDeadline = null
            return null
        }
        val down = pressed.remove(event.deviceId) ?: return null
        if (pressed.isNotEmpty()) return null
        lastReleaseMs = event.timeMs
        quietUntil = receivedAt + MULTI_PRESS_MS
        if (multiple || event.timeMs < down.loggedAt) return null
        val duration = event.timeMs - down.loggedAt
        val elapsed = receivedAt - down.receivedAt
        // The log clock can jump on a wall-clock correction. Confirm against uptime too.
        if (duration >= TEARDOWN_PRESS_MS) {
            return ActionKeyGesture.TEARDOWN.takeIf { elapsed >= TEARDOWN_PRESS_MS }
        }
        if (duration >= TOGGLE_HYDRATION_PRESS_MS) {
            return ActionKeyGesture.TOGGLE_HYDRATION.takeIf { elapsed >= TOGGLE_HYDRATION_PRESS_MS }
        }
        shortPressDeadline = receivedAt + MULTI_PRESS_MS + 1
        return null
    }

    fun onTimeout(now: Long): ActionKeyGesture? {
        val deadline = shortPressDeadline ?: return null
        if (now < deadline) return null
        shortPressDeadline = null
        return ActionKeyGesture.SHORT
    }

    fun reset() {
        pressed.clear()
        multiple = false
        lastReleaseMs = null
        quietUntil = null
        shortPressDeadline = null
    }

    private companion object {
        const val TOGGLE_HYDRATION_PRESS_MS = 5_000L
        const val TEARDOWN_PRESS_MS = 15_000L
        const val MULTI_PRESS_MS = 250L
    }
}
