package app.tekit.daemon.core.device

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitch
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * Which package came to the foreground when, read from UsageStats. The system Context's calls
 * carry uid 1000, which UsageStatsService lets read every package's events without the
 * PACKAGE_USAGE_STATS app op.
 */
internal object ForegroundUsage {
    fun switches(system: SystemContext, params: ForegroundSwitchesParams): ForegroundSwitches {
        val manager = system.context.getSystemService(UsageStatsManager::class.java)
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the usage stats service is unavailable")
        val until = System.currentTimeMillis()
        if (params.since >= until) return ForegroundSwitches(until, emptyList())
        val events = try {
            manager.queryEvents(params.since, until)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not read usage events: ${failure.describe()}", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.UNAVAILABLE, "could not read usage events: ${failure.describe()}", failure)
        }
        val ignored = params.ignoredActivities.toSet()
        val switches = ArrayDeque<ForegroundSwitch>()
        var previous: String? = null
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            // MOVE_TO_FOREGROUND, renamed ACTIVITY_RESUMED in Android 10 with the same value.
            @Suppress("DEPRECATION")
            if (event.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
            val packageName = event.packageName ?: continue
            if ("$packageName/${event.className}" in ignored) continue
            if (packageName == previous) continue
            previous = packageName
            switches.addLast(ForegroundSwitch(packageName, event.timeStamp))
            if (switches.size > ForegroundSwitches.MAX_SWITCHES) switches.removeFirst()
        }
        return ForegroundSwitches(until, switches.toList())
    }
}
