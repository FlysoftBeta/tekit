package app.tekit.daemon

import android.app.usage.IUsageStatsManager
import android.app.usage.UsageEvents
import android.os.Build
import android.os.RemoteException
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitch
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * Which package came to the foreground when, read from UsageStats.
 *
 * The App supplies the `usagestats` binder and the target user of the Primary session. The call is
 * made by this process (uid 1000), which
 * UsageStatsService authorizes without the PACKAGE_USAGE_STATS app op; the daemon's vendor domain
 * cannot look the service up itself.
 */
internal object ForegroundUsage {
    /** MOVE_TO_FOREGROUND, renamed ACTIVITY_RESUMED in Android 10 with the same value. */
    @Suppress("DEPRECATION")
    private val RESUME_EVENT: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        UsageEvents.Event.ACTIVITY_RESUMED
    } else {
        UsageEvents.Event.MOVE_TO_FOREGROUND
    }

    fun switches(
        manager: IUsageStatsManager,
        params: ForegroundSwitchesParams,
        userId: Int,
    ): ForegroundSwitches {
        val until = System.currentTimeMillis()
        if (params.since >= until) {
            return ForegroundSwitches(until, emptyList())
        }
        val events = try {
            manager.queryEventsForUser(
                params.since,
                until,
                userId,
                CALLING_PACKAGE,
            )
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "could not read usage events: ${failure.describe()}",
                failure,
            )
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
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

    private const val CALLING_PACKAGE = "android"
}

/** One activity resume of the target user, before the merge; [className] is the resumed activity's class. */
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
