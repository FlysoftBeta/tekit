package app.tekit.ui

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import app.tekit.R
import app.tekit.primary.apps.ProfileUninstall
import app.tekit.primary.apps.ProfileUninstallOutcome

internal val ProfileUninstallOutcome.messageResource: Int
    get() = when (this) {
        ProfileUninstallOutcome.REMOVED -> R.string.apps_inside_uninstall_done
        ProfileUninstallOutcome.PRESENT -> R.string.apps_inside_uninstall_present
        ProfileUninstallOutcome.UNCONFIRMED -> R.string.apps_inside_uninstall_unknown
        ProfileUninstallOutcome.CANCELLED -> R.string.apps_inside_uninstall_cancelled
        ProfileUninstallOutcome.FAILED -> R.string.apps_inside_uninstall_failed
    }

internal val ProfileUninstallSaver: Saver<ProfileUninstall, Any> = listSaver(
    save = { listOf(it.pendingPackage, it.awaitingActivityResult, it.outcome?.name) },
    restore = {
        ProfileUninstall(
            pendingPackage = it[0] as String?,
            awaitingActivityResult = it[1] as Boolean,
            outcome = (it[2] as String?)?.let { name -> ProfileUninstallOutcome.valueOf(name) },
        )
    },
)
