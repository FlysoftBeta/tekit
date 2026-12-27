package app.tekit.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.maintenance.ManualUninstall
import app.tekit.maintenance.ManualUninstallState
import app.tekit.protocol.TeardownStep

/** One line of the uninstall plan; [teardown] is null for the daemon-free manual fallback. */
internal enum class UninstallStep(@StringRes val title: Int, val teardown: TeardownStep?) {
    UNINSTALL_APPS(R.string.teardown_step_uninstall_apps, TeardownStep.UNINSTALL_APPS),
    MDM_ROWS(R.string.teardown_step_mdm_rows, TeardownStep.MDM_ROWS),
    MDM_POLICY(R.string.teardown_step_mdm_policy, TeardownStep.MDM_POLICY),
    SYSTEM(R.string.teardown_step_system, TeardownStep.SYSTEM),
    UNINSTALL_SELF(R.string.teardown_step_uninstall_self, TeardownStep.UNINSTALL_SELF),

    /** Without the daemon: the system uninstaller can remove only managed apps. */
    MANUAL_UNINSTALL(R.string.uninstall_step_manual, null),
}

/** A step of the plan; [unavailableReason] is set when the current state cannot carry it out. */
internal data class PlannedStep(val step: UninstallStep, @StringRes val unavailableReason: Int?) {
    val available: Boolean get() = unavailableReason == null
}

/**
 * The best uninstall the current device state allows, in full: the steps it cannot carry out stay
 * in the list, greyed out with the reason, so the user sees what will be left behind.
 */
internal object UninstallPlanner {
    fun plan(daemonConnected: Boolean): List<PlannedStep> {
        if (!daemonConnected) {
            return UninstallStep.entries.map { step ->
                PlannedStep(step, if (step.teardown != null) R.string.uninstall_needs_daemon else null)
            }
        }
        return UninstallStep.entries
            .filter { it.teardown != null }
            .map { PlannedStep(it, null) }
    }
}

/**
 * The uninstall plan and its two paths: the full daemon teardown, or the daemon-free manual
 * sequence that asks the system uninstaller for each managed app. Removing tekit also requires
 * the managed profile, which only the uid-1000 daemon can remove.
 */
@Composable
internal fun UninstallDialog(
    snapshot: ProductRuntime.Snapshot,
    busy: Boolean,
    manual: ManualUninstallState,
    controller: ManualUninstall,
    onTeardown: () -> Unit,
    onDismiss: () -> Unit,
) {
    val connected = snapshot.daemonConnected
    val plan = UninstallPlanner.plan(connected)
    var launchedAttempt by rememberSaveable { mutableStateOf<Long?>(null) }
    var launchFailed by rememberSaveable { mutableStateOf(false) }
    val uninstaller = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        launchedAttempt?.let(controller::promptReturned)
        launchedAttempt = null
    }

    val target = manual.packages.firstOrNull()
    fun openPrompt() {
        if (target == null || launchedAttempt != null) return
        val attempt = controller.openPrompt(target, manual.attempt) ?: return
        launchedAttempt = attempt
        launchFailed = false
        try {
            uninstaller.launch(Intent(Intent.ACTION_DELETE, Uri.parse("package:$target")))
        } catch (_: ActivityNotFoundException) {
            launchedAttempt = null
            launchFailed = true
            controller.promptFailed(attempt)
        }
    }

    LaunchedEffect(target, manual.attempt, launchedAttempt) {
        if (!manual.active) launchedAttempt = null
        if (manual.attempt == null && !launchFailed) openPrompt()
    }
    val working = busy || manual.active
    val dismiss = {
        if (!working) {
            controller.dismiss()
            onDismiss()
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.maintenance_teardown)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.Small),
            ) {
                Text(
                    text = stringResource(
                        if (connected) R.string.uninstall_hint_connected else R.string.uninstall_hint_partial,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                plan.forEach { PlanLine(it) }
                if (target != null) {
                    Progress(stringResource(R.string.uninstall_manual_running, target))
                }
                if (launchFailed) {
                    Text(
                        text = stringResource(R.string.uninstall_manual_launch_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (manual.finished) {
                    Text(
                        text = stringResource(R.string.uninstall_manual_stopped),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    when {
                        manual.active -> openPrompt()
                        connected -> {
                            onTeardown()
                            onDismiss()
                        }
                        else -> {
                            launchFailed = false
                            controller.start(snapshot.state.managedApps)
                        }
                    }
                },
                enabled = !busy && if (manual.active) launchedAttempt == null else plan.any { it.available },
            ) {
                Text(
                    text = stringResource(if (manual.active) R.string.uninstall_continue else R.string.uninstall_confirm),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    controller.dismiss()
                    onDismiss()
                },
                enabled = !busy && launchedAttempt == null,
            ) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun PlanLine(planned: PlannedStep) {
    val colors = MaterialTheme.colorScheme
    val tint = if (planned.available) colors.primary else colors.onSurface.copy(alpha = UninstallDisabledAlpha)
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
        Icon(
            imageVector = if (planned.available) TekitIcons.Check else TekitIcons.Close,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(Spacing.IconMedium),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.XSmall)) {
            Text(
                text = stringResource(planned.step.title),
                color = if (planned.available) {
                    colors.onSurface
                } else {
                    colors.onSurface.copy(alpha = UninstallDisabledAlpha)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            planned.unavailableReason?.let { reason ->
                Text(
                    text = stringResource(reason),
                    color = colors.onSurface.copy(alpha = UninstallDisabledAlpha),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun Progress(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
    ) {
        CircularProgressIndicator(Modifier.size(Spacing.IconMedium), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

private const val UninstallDisabledAlpha = 0.38f
