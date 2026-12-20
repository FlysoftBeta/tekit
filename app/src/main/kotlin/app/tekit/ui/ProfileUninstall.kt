package app.tekit.ui

import android.app.Activity
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import app.tekit.R
import app.tekit.primary.apps.ProfileApp

internal class ProfileUninstall private constructor(
    private val pendingPackage: String? = null,
    val awaitingActivityResult: Boolean = false,
    val message: Int? = null,
) {
    fun receiveActivityResult(resultCode: Int): ProfileUninstall = when (resultCode) {
        Activity.RESULT_OK -> if (pendingPackage == null) {
            ProfileUninstall(message = R.string.apps_inside_uninstall_unknown)
        } else {
            ProfileUninstall(pendingPackage = pendingPackage)
        }
        Activity.RESULT_CANCELED -> ProfileUninstall(message = R.string.apps_inside_uninstall_cancelled)
        else -> Failed
    }

    fun readback(result: Result<List<ProfileApp>>): ProfileUninstall {
        val packageName = pendingPackage ?: return this
        if (awaitingActivityResult) return this
        val apps = result.getOrNull() ?: return ProfileUninstall(
            pendingPackage = packageName,
            message = R.string.apps_inside_uninstall_unknown,
        )
        val outcome = if (apps.any { it.packageName == packageName }) {
            R.string.apps_inside_uninstall_present
        } else {
            R.string.apps_inside_uninstall_done
        }
        return ProfileUninstall(message = outcome)
    }

    companion object {
        val Idle = ProfileUninstall()
        val Failed = ProfileUninstall(message = R.string.apps_inside_uninstall_failed)

        fun start(packageName: String) =
            ProfileUninstall(pendingPackage = packageName, awaitingActivityResult = true)

        val Saver: Saver<ProfileUninstall, Any> = listSaver(
            save = { listOf(it.pendingPackage, it.awaitingActivityResult, it.message) },
            restore = { ProfileUninstall(it[0] as String?, it[1] as Boolean, it[2] as Int?) },
        )
    }
}
