package app.tekit.daemon

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitch
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * Which package came to the foreground when, read from UsageStats.
 *
 * The system Context's calls carry uid 1000, which UsageStatsService lets read every package's
 * events without the PACKAGE_USAGE_STATS app op.
 */
internal object ForegroundUsage {
    /** MOVE_TO_FOREGROUND, renamed ACTIVITY_RESUMED in Android 10 with the same value. */
    @Suppress("DEPRECATION")
    private val RESUME_EVENT: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        UsageEvents.Event.ACTIVITY_RESUMED
    } else {
        UsageEvents.Event.MOVE_TO_FOREGROUND
    }

    fun switches(system: Context, params: ForegroundSwitchesParams): ForegroundSwitches {
        val manager = system.getSystemService(UsageStatsManager::class.java)
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the usage stats service is unavailable")
        val until = System.currentTimeMillis()
        if (params.since >= until) {
            return ForegroundSwitches(until, emptyList())
        }
        val events = try {
            manager.queryEvents(params.since, until)
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "could not read usage events: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "could not read usage events: ${failure.describe()}",
                failure,
            )
        } ?: return ForegroundSwitches(until, emptyList())
        val resumes = ArrayList<ForegroundResume>()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType != RESUME_EVENT) continue
            val packageName = event.packageName ?: continue
            resumes += ForegroundResume(packageName, event.className, event.timeStamp)
        }
        return ForegroundSwitches(
            until = until,
            switches = mergeForegroundSwitches(resumes, params.ignoredActivities.toSet()),
        )
    }
}

/** One activity resume of user 0, before the merge; [className] is the resumed activity's class. */
internal data class ForegroundResume(
    val packageName: String,
    val className: String?,
    val at: Long,
)

/**
 * Merges resumes into switches: consecutive resumes of the same package are one switch, an ignored
 * activity is skipped as if it never happened, and only the newest [ForegroundSwitches.MAX_SWITCHES]
 * survive. The order is the event order, oldest first.
 */
internal fun mergeForegroundSwitches(
    resumes: List<ForegroundResume>,
    ignoredActivities: Set<String>,
): List<ForegroundSwitch> {
    val switches = ArrayDeque<ForegroundSwitch>()
    var previous: String? = null
    for (resume in resumes) {
        if (resume.packageName.isBlank()) continue
        if ("${resume.packageName}/${resume.className}" in ignoredActivities) continue
        if (resume.packageName == previous) continue
        previous = resume.packageName
        switches.addLast(ForegroundSwitch(resume.packageName, resume.at))
        if (switches.size > ForegroundSwitches.MAX_SWITCHES) {
            switches.removeFirst()
        }
    }
    return switches.toList()
}
