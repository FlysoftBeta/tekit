package app.tekit.ui

import android.content.Intent
import androidx.annotation.StringRes
import app.tekit.R
import app.tekit.primary.apps.InstallTarget
import app.tekit.primary.apps.PackageVersion

/** Presentation and available actions for the selected installation target. */
internal enum class InstallMode(val target: InstallTarget) {
    PROFILE(InstallTarget.MANAGED_PROFILE),
    OUTSIDE_READY(InstallTarget.MAIN_USER),
    OUTSIDE_OFFLINE(InstallTarget.MAIN_USER);

    @get:StringRes
    val title: Int
        get() = when (target) {
            InstallTarget.MANAGED_PROFILE -> R.string.apps_inside_title
            InstallTarget.MAIN_USER -> R.string.apps_tab_outside
        }

    val needsDaemon: Boolean get() = this == OUTSIDE_OFFLINE
    private val canRegister: Boolean get() = this == OUTSIDE_READY

    fun buttons(state: InstallUiState): List<InstallButton> = buildList {
        when (state) {
            InstallUiState.Preparing -> add(InstallButton(R.string.cancel, InstallAction.Close))
            is InstallUiState.Ready -> {
                if (needsDaemon) {
                    add(InstallButton(R.string.install_open_tekit, InstallAction.OpenTekit))
                } else {
                    val version = versionChangeOf(state.facts.version, state.facts.current)
                    add(InstallButton(version.action, InstallAction.Install))
                    if (canRegister) {
                        add(InstallButton(R.string.apps_register, InstallAction.Register))
                    }
                }
                add(InstallButton(R.string.cancel, InstallAction.Close))
            }
            is InstallUiState.ConfirmRegistration -> {
                if (canRegister) {
                    add(InstallButton(R.string.apps_register_confirm_action, InstallAction.ConfirmRegistration))
                }
                add(InstallButton(R.string.cancel, InstallAction.Review))
            }
            is InstallUiState.Registered -> {
                add(InstallButton(R.string.apps_review_package, InstallAction.Review))
                add(InstallButton(R.string.install_finish, InstallAction.Close))
            }
            is InstallUiState.Done -> {
                state.launch?.let { add(InstallButton(R.string.install_open_app, InstallAction.OpenApp(it))) }
                add(InstallButton(R.string.install_finish, InstallAction.Close))
            }
            is InstallUiState.InstallFailed, is InstallUiState.RegistrationFailed -> {
                val retry = when {
                    state is InstallUiState.InstallFailed && !needsDaemon -> InstallAction.Install
                    state is InstallUiState.RegistrationFailed && canRegister -> InstallAction.Register
                    else -> null
                }
                if (retry != null) {
                    add(InstallButton(R.string.install_retry, retry))
                    if (canRegister) {
                        add(InstallButton(R.string.apps_review_package, InstallAction.Review))
                    }
                }
                if (state.facts.plan.splits.isNotEmpty()) {
                    add(InstallButton(R.string.install_splits_change, InstallAction.ChangeSplits))
                }
                add(InstallButton(R.string.install_close, InstallAction.Close))
            }
            is InstallUiState.PreparationFailed, is InstallUiState.OutsideInstallPending ->
                add(InstallButton(R.string.install_close, InstallAction.Close))
            is InstallUiState.ProfileInstallUnconfirmed ->
                add(InstallButton(R.string.install_finish, InstallAction.Close))
            is InstallUiState.Working -> Unit
        }
    }
}

internal data class InstallButton(@StringRes val label: Int, val action: InstallAction)

internal sealed interface InstallAction {
    data object Install : InstallAction
    data object Register : InstallAction
    data object ConfirmRegistration : InstallAction
    data object Review : InstallAction
    data object ChangeSplits : InstallAction
    data object OpenTekit : InstallAction
    data class OpenApp(val intent: Intent) : InstallAction
    data object Close : InstallAction
}

/** How the opened version relates to the installed one, with the texts that say so. */
internal enum class VersionChangeKind(val version: Int, val action: Int) {
    NEW(R.string.install_version, R.string.install_action_install),
    UPGRADE(R.string.install_version_upgrade, R.string.install_action_upgrade),
    REINSTALL(R.string.install_version_reinstall, R.string.install_action_reinstall),
    DOWNGRADE(R.string.install_version_downgrade, R.string.install_action_downgrade),
}

internal fun versionChangeOf(version: PackageVersion, current: PackageVersion?): VersionChangeKind {
    if (current == null) return VersionChangeKind.NEW
    return when {
        version.code > current.code -> VersionChangeKind.UPGRADE
        version.code == current.code -> VersionChangeKind.REINSTALL
        else -> VersionChangeKind.DOWNGRADE
    }
}
