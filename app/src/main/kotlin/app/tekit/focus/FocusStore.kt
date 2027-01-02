package app.tekit.focus

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.ZonedDateTime

internal const val MINUTE_MS = 60_000L
internal const val FOCUS_WARNING_MS = 3 * MINUTE_MS
internal const val FOCUS_EXTENSION_WINDOW_MS = 5 * MINUTE_MS
private const val RETENTION_MS = 30 * 24 * 60 * MINUTE_MS

@Serializable
internal enum class FocusIntent(val minutes: List<Int>) {
    Quick(listOf(5, 10)),
    Study(listOf(10, 20, 30)),
    Explore(listOf(10, 20, 30)),
    Entertainment(listOf(10, 20, 30)),
}

@Serializable
internal data class FocusSession(
    val intent: FocusIntent,
    val start: Long,
    val end: Long,
    val plannedMinutes: Int,
)

@Serializable
internal data class AppUse(val packageName: String, val start: Long, val end: Long)

@Serializable
internal data class FocusLease(
    val session: FocusSession,
    val deadline: Long,
    val boot: Int,
    val notifyOnExpiry: Boolean = false,
)

@Serializable
internal data class FocusRecord(
    val selected: Set<String> = emptySet(),
    val lease: FocusLease? = null,
    val sessions: List<FocusSession> = emptyList(),
    val usage: List<AppUse> = emptyList(),
    val usageSince: Long = 0,
) {
    fun active(now: Long, boot: Int) = lease?.takeIf { it.boot == boot && now < it.deadline }

    fun extend(now: Long, boot: Int, expectedDeadline: Long, minutes: Int): FocusRecord {
        val active = active(now, boot)?.takeIf { it.deadline == expectedDeadline } ?: return this
        if (active.deadline - now > FOCUS_EXTENSION_WINDOW_MS || minutes !in active.session.intent.minutes) return this
        val session = active.session.copy(
            end = active.session.end + minutes * MINUTE_MS,
            plannedMinutes = active.session.plannedMinutes + minutes,
        )
        return copy(
            lease = active.copy(session = session, deadline = active.deadline + minutes * MINUTE_MS),
            sessions = sessions.map { if (it == active.session) session else it },
        )
    }
}

/** Main-process owner of the usage schedule, app selections, focus lease and local history. */
internal class FocusStore(context: Context) {
    private val preferences = context.getSharedPreferences("digital-wellbeing", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private val bootWall = System.currentTimeMillis() - SystemClock.elapsedRealtime()
    private val state = MutableStateFlow(loadRecord())
    val records = state.asStateFlow()
    private val scheduleState = MutableStateFlow(
        preferences.getString("usageSchedule", null)?.let { raw ->
            runCatching { json.decodeFromString<UsageSchedule>(raw) }.getOrNull()
        } ?: UsageSchedule(),
    )
    val schedule = scheduleState.asStateFlow()

    fun active() = state.value.active(SystemClock.elapsedRealtime(), boot)

    fun requiresFocus(packageName: String, managedApps: Collection<String>, now: ZonedDateTime = ZonedDateTime.now()) =
        packageName in managedApps && packageName in state.value.selected && schedule.value.at(now).requireFocus &&
            active() == null

    fun editSchedule(edit: (UsageSchedule) -> UsageSchedule) {
        val edited = edit(scheduleState.value)
        if (edited == scheduleState.value) return
        preferences.edit().putString("usageSchedule", json.encodeToString(edited)).apply()
        scheduleState.value = edited
    }

    fun select(packageName: String, selected: Boolean) {
        val record = state.value
        update(record.copy(selected = if (selected) record.selected + packageName else record.selected - packageName))
    }

    fun start(intent: FocusIntent, minutes: Int): Boolean {
        if (minutes !in intent.minutes || active() != null) return false
        val record = state.value
        val start = System.currentTimeMillis()
        val duration = minutes * MINUTE_MS
        val session = FocusSession(intent, start, start + duration, minutes)
        update(
            record.copy(
                lease = FocusLease(session, SystemClock.elapsedRealtime() + duration, boot, notifyOnExpiry = true),
                sessions = record.sessions.filter { it.end > start - RETENTION_MS } + session,
            ),
        )
        return true
    }

    fun extend(expectedDeadline: Long, minutes: Int): Boolean {
        val current = state.value
        val extended = current.extend(SystemClock.elapsedRealtime(), boot, expectedDeadline, minutes)
        if (extended == current) return false
        update(extended)
        return true
    }

    fun acknowledgeExpiry(deadline: Long) {
        val record = state.value
        if (record.lease?.deadline == deadline && active() == null) update(record.copy(lease = null))
    }

    fun end() {
        val lease = active() ?: return
        val record = state.value
        val elapsed = lease.session.plannedMinutes * MINUTE_MS - (lease.deadline - SystemClock.elapsedRealtime())
        val completed = lease.session.copy(end = lease.session.start + elapsed.coerceAtLeast(0))
        update(record.copy(lease = null, sessions = record.sessions.dropLast(1) + completed))
    }

    fun addUse(packageName: String, start: Long, end: Long) {
        val record = state.value
        val observedStart = maxOf(start, record.usageSince)
        if (end <= observedStart) return
        val recent = record.usage.filter { it.end > end - RETENTION_MS }
        val previous = recent.lastOrNull()
        val usage = if (previous?.packageName == packageName && previous.end == observedStart) {
            recent.dropLast(1) + previous.copy(end = end)
        } else {
            recent + AppUse(packageName, observedStart, end)
        }
        update(record.copy(usage = usage))
    }

    fun clearHistory(now: Long) {
        val record = state.value
        update(record.copy(sessions = listOfNotNull(active()?.session), usage = emptyList(), usageSince = now))
    }

    private fun loadRecord(): FocusRecord {
        val saved = preferences.getString("record", null)?.let { raw ->
            runCatching { json.decodeFromString<FocusRecord>(raw) }.getOrNull()
        } ?: return FocusRecord()
        val restored = saved.afterBoot(boot, bootWall).withExpiryNotifications(SystemClock.elapsedRealtime(), boot)
        if (restored != saved) preferences.edit().putString("record", json.encodeToString(restored)).apply()
        return restored
    }

    private fun update(record: FocusRecord) {
        if (record == state.value) return
        preferences.edit().putString("record", json.encodeToString(record)).apply()
        state.value = record
    }
}

internal fun FocusRecord.withExpiryNotifications(now: Long, boot: Int): FocusRecord {
    val saved = lease ?: return this
    if (saved.notifyOnExpiry) return this
    return copy(lease = active(now, boot)?.copy(notifyOnExpiry = true))
}

internal fun FocusRecord.afterBoot(boot: Int, bootWall: Long): FocusRecord {
    val saved = lease ?: return this
    if (saved.boot == boot) return this
    val completed = saved.session.copy(end = bootWall.coerceIn(saved.session.start, saved.session.end))
    return copy(lease = null, sessions = sessions.map { if (it == saved.session) completed else it })
}

internal fun overlap(start: Long, end: Long, from: Long, until: Long): Long =
    (minOf(end, until) - maxOf(start, from)).coerceAtLeast(0)
