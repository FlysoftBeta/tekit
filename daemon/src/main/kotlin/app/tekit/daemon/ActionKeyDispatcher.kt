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
        HydrationState.NOT_HYDRATED -> ActionKeyAction.HYDRATE.takeIf { this == TOGGLE_HYDRATION }
        HydrationState.APP_READY -> null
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
    private var sequenceDevice: Int? = null
    private var invalidSequence = false
    private var shortPresses = 0
    private var lastReleaseMs: Long? = null
    var sequenceDeadline: Long? = null
        private set

    fun onEvent(event: ActionKeyEvent, receivedAt: Long): ActionKeyGesture? {
        if (event.down) {
            if (event.deviceId in pressed) return null
            val withinSequence = lastReleaseMs?.let { event.timeMs - it in 0..MULTI_PRESS_MS } == true ||
                sequenceDeadline?.let { receivedAt < it } == true
            var completed: ActionKeyGesture? = null
            if (pressed.isEmpty() && !withinSequence) {
                completed = onTimeout(receivedAt)
                sequenceDevice = event.deviceId
            }
            if (pressed.isNotEmpty() || event.deviceId != sequenceDevice) invalidSequence = true
            pressed[event.deviceId] = Press(event.timeMs, receivedAt)
            sequenceDeadline = null
            return completed
        }
        val down = pressed.remove(event.deviceId) ?: return null
        if (pressed.isNotEmpty()) return null
        val isolated = lastReleaseMs == null
        lastReleaseMs = event.timeMs
        sequenceDeadline = receivedAt + MULTI_PRESS_MS + 1
        if (invalidSequence) return null
        val duration = event.timeMs - down.loggedAt
        if (duration in 0 until SHORT_PRESS_LIMIT_MS) {
            shortPresses++
            return null
        }
        invalidSequence = true
        // The log clock can jump on a wall-clock correction. Confirm holds against uptime too.
        return ActionKeyGesture.TEARDOWN.takeIf {
            isolated && duration >= TEARDOWN_PRESS_MS && receivedAt - down.receivedAt >= TEARDOWN_PRESS_MS
        }
    }

    fun onTimeout(now: Long): ActionKeyGesture? {
        val deadline = sequenceDeadline ?: return null
        if (now < deadline) return null
        val gesture = when {
            invalidSequence -> null
            shortPresses == 1 -> ActionKeyGesture.SHORT
            shortPresses == 3 -> ActionKeyGesture.TOGGLE_HYDRATION
            else -> null
        }
        reset()
        return gesture
    }

    fun reset() {
        pressed.clear()
        sequenceDevice = null
        invalidSequence = false
        shortPresses = 0
        lastReleaseMs = null
        sequenceDeadline = null
    }

    private companion object {
        const val SHORT_PRESS_LIMIT_MS = 5_000L
        const val TEARDOWN_PRESS_MS = 15_000L
        const val MULTI_PRESS_MS = 250L
    }
}
