package app.tekit.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.R
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownFailure
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownStep
import app.tekit.state.ProductRuntime
import app.tekit.state.SystemdConnection
import app.tekit.state.connected
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One line of the uninstall plan. The first six are the daemon's [TeardownStep]s. */
internal enum class UninstallStep(@StringRes val title: Int, val teardown: TeardownStep?) {
    UNINSTALL_APPS(R.string.uninstall_step_apps, TeardownStep.UNINSTALL_APPS),
    MDM_DATABASES(R.string.uninstall_step_mdm_databases, TeardownStep.MDM_DATABASES),
    MDM_POLICY(R.string.uninstall_step_mdm_policy, TeardownStep.MDM_POLICY),
    SYSTEM(R.string.uninstall_step_system, TeardownStep.SYSTEM),
    DAEMON_DATA(R.string.uninstall_step_daemon_data, TeardownStep.DAEMON_DATA),
    UNINSTALL_SELF(R.string.uninstall_step_self, TeardownStep.UNINSTALL_SELF),

    /** Without the daemon: the system uninstaller asks for each app, `app.tekit` last. */
    MANUAL_UNINSTALL(R.string.uninstall_step_manual, null),
}

/** A step of the plan; [unavailableReason] is set when this device state cannot carry it out. */
internal data class PlannedStep(val step: UninstallStep, @StringRes val unavailableReason: Int?) {
    val available: Boolean get() = unavailableReason == null
}

/**
 * The best uninstall the device state allows, listed in full: the steps it cannot carry out stay in
 * the list, greyed out with the reason, so the user sees what will be left behind.
 */
internal object UninstallPlanner {
    fun plan(daemonConnected: Boolean, rootdRunning: Boolean): List<PlannedStep> {
        if (!daemonConnected) {
            return UninstallStep.entries.map { step ->
                PlannedStep(step, if (step.teardown != null) R.string.uninstall_needs_daemon else null)
            }
        }
        return UninstallStep.entries
            .filter { it.teardown != null }
            .map { step ->
                val needsRootd = step == UninstallStep.MDM_DATABASES || step == UninstallStep.DAEMON_DATA
                PlannedStep(step, if (needsRootd && !rootdRunning) R.string.uninstall_needs_rootd else null)
            }
    }
}

internal sealed interface UninstallRun {
    data object Idle : UninstallRun

    data object Running : UninstallRun

    /** The daemon replied; it is removing its own files and tekit now, which ends this process. */
    data object Finishing : UninstallRun

    /**
     * The system uninstaller asks for [packages] one at a time. [launched] is set once the head's
     * uninstaller is on screen, so recreating the activity does not open it twice.
     */
    data class Manual(val packages: List<String>, val launched: Boolean = false) : UninstallRun

    /** The manual uninstall ended without tekit being removed (the user cancelled it). */
    data object ManualStopped : UninstallRun

    data class Failed(val failures: List<TeardownFailure>, val error: RpcError?) : UninstallRun
}

internal class UninstallViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableRun = MutableStateFlow<UninstallRun>(UninstallRun.Idle)
    val run: StateFlow<UninstallRun> = mutableRun.asStateFlow()

    fun start(plan: List<PlannedStep>) {
        val current = mutableRun.value
        if (current != UninstallRun.Idle && current !is UninstallRun.Failed && current != UninstallRun.ManualStopped) return
        val steps = plan.filter { it.available }.map { it.step }
        val appState = ProductRuntime.state.value
        val managed = appState?.managedApps.orEmpty()
        if (UninstallStep.MANUAL_UNINSTALL in steps) {
            mutableRun.value = UninstallRun.Manual(managed - Endpoints.APP_PACKAGE + Endpoints.APP_PACKAGE)
            return
        }
        mutableRun.value = UninstallRun.Running
        viewModelScope.launch {
            val params = TeardownParams(
                steps = steps.mapNotNull { it.teardown },
                managedApps = managed,
                mdmPackages = (managed + appState?.mdmScope.orEmpty()).distinct() - Endpoints.APP_PACKAGE,
            )
            mutableRun.value = try {
                val result = SystemdConnection.call(Methods.SystemdTeardown, params)
                if (result.failures.isEmpty()) UninstallRun.Finishing else UninstallRun.Failed(result.failures, null)
            } catch (failure: RpcException) {
                UninstallRun.Failed(emptyList(), failure.toError())
            }
        }
    }

    /** Returns the package whose uninstaller to open now, or null when it is already open. */
    fun manualLaunch(): String? {
        val manual = mutableRun.value as? UninstallRun.Manual ?: return null
        if (manual.launched) return null
        mutableRun.value = manual.copy(launched = true)
        return manual.packages.first()
    }

    /** The system uninstaller returned for the head of the queue; tekit itself never returns here. */
    fun manualNext() {
        val manual = mutableRun.value as? UninstallRun.Manual ?: return
        val rest = manual.packages.drop(1)
        mutableRun.value = if (rest.isEmpty()) UninstallRun.ManualStopped else UninstallRun.Manual(rest)
    }

    fun reset() {
        if (mutableRun.value == UninstallRun.Running || mutableRun.value == UninstallRun.Finishing) return
        mutableRun.value = UninstallRun.Idle
    }
}

/** Shows the plan for the current device state; the user confirms it as a whole. */
@Composable
internal fun UninstallDialog(onDismiss: () -> Unit) {
    val uninstall: UninstallViewModel = viewModel()
    val run by uninstall.run.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val plan = UninstallPlanner.plan(
        daemonConnected = connection.connected,
        rootdRunning = connection.status?.rootd != null,
    )
    val uninstaller = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        uninstall.manualNext()
    }
    LaunchedEffect(run) {
        val packageName = uninstall.manualLaunch() ?: return@LaunchedEffect
        uninstaller.launch(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
    }
    val busy = run == UninstallRun.Running || run == UninstallRun.Finishing || run is UninstallRun.Manual
    val close = {
        uninstall.reset()
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(stringResource(R.string.uninstall_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.uninstall_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                plan.forEach { PlanLine(it) }
                RunStatus(run)
            }
        },
        confirmButton = {
            TextButton(
                onClick = { uninstall.start(plan) },
                enabled = !busy && plan.any { it.available },
            ) {
                Text(
                    text = stringResource(if (run is UninstallRun.Failed) R.string.uninstall_retry else R.string.uninstall_confirm),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = close, enabled = !busy) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun PlanLine(planned: PlannedStep) {
    val colors = MaterialTheme.colorScheme
    val tint = if (planned.available) colors.primary else colors.onSurface.copy(alpha = DISABLED_ALPHA)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(
            painter = painterResource(if (planned.available) R.drawable.ic_check else R.drawable.ic_close),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(planned.step.title),
                color = if (planned.available) colors.onSurface else colors.onSurface.copy(alpha = DISABLED_ALPHA),
                style = MaterialTheme.typography.bodyMedium,
            )
            planned.unavailableReason?.let { reason ->
                Text(
                    text = stringResource(reason),
                    color = colors.onSurface.copy(alpha = DISABLED_ALPHA),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun RunStatus(run: UninstallRun) {
    when (run) {
        UninstallRun.Idle -> Unit
        UninstallRun.Running -> Progress(stringResource(R.string.uninstall_running))
        UninstallRun.Finishing -> Progress(stringResource(R.string.uninstall_finishing))
        is UninstallRun.Manual -> Progress(stringResource(R.string.uninstall_manual_running, run.packages.first()))
        UninstallRun.ManualStopped -> Text(
            text = stringResource(R.string.uninstall_manual_stopped),
            style = MaterialTheme.typography.bodyMedium,
        )
        is UninstallRun.Failed -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            run.error?.let { Failure(it.message) }
            run.failures.forEach { failure ->
                val step = UninstallStep.entries.first { it.teardown == failure.step }
                Failure(stringResource(R.string.uninstall_step_failed, stringResource(step.title), failure.error.message))
            }
        }
    }
}

@Composable
private fun Progress(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Failure(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(top = 2.dp),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}

private const val DISABLED_ALPHA = 0.38f
