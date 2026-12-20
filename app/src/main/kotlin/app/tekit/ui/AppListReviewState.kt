package app.tekit.ui

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tekit.R
import app.tekit.primary.mdm.PrimaryAppList
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The OEM application-list update, from the fetch to the applied result. */
internal sealed interface AppListUpdateState {
    data object Idle : AppListUpdateState

    /** Fetching the OEM list and asking the daemon for a plan. */
    class Planning(val generation: Long) : AppListUpdateState {
        var fetchJob: Job? = null
    }

    /** The planned changes wait for the user; [blocklistError] is the last blocklist save failure. */
    data class Review(
        val plan: AppListPlan,
        val request: Planning,
        val blocklistError: String? = null,
    ) : AppListUpdateState

    data object PlanExpired : AppListUpdateState

    /** Writing the selected changes; nothing is left to review. */
    data object Applying : AppListUpdateState

    data class Done(val message: String) : AppListUpdateState

    data class Failed(val message: String) : AppListUpdateState

    val requestInProgress: Planning?
        get() = when (this) {
            is Planning -> this
            is Review -> request
            else -> null
        }

    fun expirePlan(generation: Long?): AppListUpdateState {
        val request = requestInProgress ?: return this
        return if (request.generation == generation) this else PlanExpired
    }

    fun acceptsPlan(request: Planning, generation: Long?): Boolean =
        requestInProgress === request && request.generation == generation
}

@Stable
internal class AppListReviewState(
    private val appList: PrimaryAppList,
    private val readyDaemonGeneration: () -> Long?,
    private val context: Context,
    private val scope: CoroutineScope,
    settingsBusy: MutableState<Boolean>,
    private val onApplied: () -> Unit,
) {
    private var busy by settingsBusy

    var status by mutableStateOf<AppListUpdateState>(AppListUpdateState.Idle)
        private set

    fun onDaemonSessionChanged() {
        expireAppListPlan(readyDaemonGeneration())
    }

    /** Fetches the OEM list and either opens the review or applies an empty plan at once. */
    fun start() {
        if (busy) return
        val generation = readyDaemonGeneration()
        expireAppListPlan(generation)
        if (generation == null) {
            if (status == AppListUpdateState.PlanExpired) return
            status = AppListUpdateState.Failed(
                context.getString(R.string.apps_update_list_daemon_required),
            )
            return
        }
        if (status is AppListUpdateState.Review ||
            status is AppListUpdateState.Planning ||
            status == AppListUpdateState.Applying
        ) {
            return
        }
        val request = AppListUpdateState.Planning(generation)
        status = request
        val fetch = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val plan = withContext(Dispatchers.IO) { appList.plan() }
                if (!acceptsAppListPlan(request)) return@launch
                if (plan.entries.isEmpty()) {
                    applyAppListPlan(plan, emptyList())
                } else {
                    status = AppListUpdateState.Review(plan, request)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (acceptsAppListPlan(request)) {
                    status = AppListUpdateState.Failed(
                        context.getString(R.string.apps_update_list_failed, failure.describe()),
                    )
                }
            } finally {
                request.fetchJob = null
            }
        }
        request.fetchJob = fetch
        fetch.start()
    }

    private fun expireAppListPlan(generation: Long?) {
        val previous = status
        val current = previous.expirePlan(generation)
        if (current !== previous) {
            status = current
            previous.requestInProgress?.fetchJob?.cancel()
        }
    }

    private fun acceptsAppListPlan(request: AppListUpdateState.Planning): Boolean {
        val generation = readyDaemonGeneration()
        expireAppListPlan(generation)
        return status.acceptsPlan(request, generation)
    }

    /** Saves [packages] as the blocklist; a failure stays inside the open review. */
    fun saveBlocklist(request: AppListUpdateState.Planning, packages: Set<String>) {
        if (!acceptsAppListPlan(request)) return
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { appList.updateBlocklist(packages) }
                null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                context.getString(R.string.apps_update_list_blocklist_failed, failure.describe())
            }
            if (!acceptsAppListPlan(request)) return@launch
            val review = status as? AppListUpdateState.Review ?: return@launch
            status = review.copy(blocklistError = error)
        }
    }

    fun apply(request: AppListUpdateState.Planning, selected: Set<AppListChangeKey>) {
        if (!acceptsAppListPlan(request)) return
        val review = status as? AppListUpdateState.Review ?: return
        applyAppListPlan(review.plan, selected.toList())
    }

    private fun applyAppListPlan(plan: AppListPlan, selected: List<AppListChangeKey>) {
        if (busy) {
            status = AppListUpdateState.Failed(
                context.getString(R.string.apps_update_list_busy),
            )
            return
        }
        busy = true
        status = AppListUpdateState.Applying
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { appList.apply(plan, selected) }
                status = AppListUpdateState.Done(
                    context.getString(
                        R.string.apps_update_list_synced,
                        result.inserted,
                        result.updated,
                        result.deleted,
                    ),
                )
                onApplied()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                status = AppListUpdateState.Failed(
                    context.getString(R.string.apps_update_list_failed, failure.describe()),
                )
            } finally {
                busy = false
            }
        }
    }

    fun dismiss(request: AppListUpdateState.Planning) {
        if (!acceptsAppListPlan(request)) return
        if (status !is AppListUpdateState.Review) return
        status = AppListUpdateState.Done(
            context.getString(R.string.apps_update_list_cancelled),
        )
    }
}
