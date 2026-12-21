package app.tekit.primary.apps

import android.app.Activity

internal enum class ProfileUninstallOutcome {
    REMOVED,
    PRESENT,
    UNCONFIRMED,
    CANCELLED,
    FAILED,
}

internal class ProfileUninstall(
    val pendingPackage: String? = null,
    val awaitingActivityResult: Boolean = false,
    val outcome: ProfileUninstallOutcome? = null,
) {
    fun receiveActivityResult(resultCode: Int): ProfileUninstall = when (resultCode) {
        Activity.RESULT_OK -> if (pendingPackage == null) {
            ProfileUninstall(outcome = ProfileUninstallOutcome.UNCONFIRMED)
        } else {
            ProfileUninstall(pendingPackage = pendingPackage)
        }
        Activity.RESULT_CANCELED -> ProfileUninstall(outcome = ProfileUninstallOutcome.CANCELLED)
        else -> Failed
    }

    fun readback(result: Result<ProfileAppInventory>): ProfileUninstall {
        val packageName = pendingPackage ?: return this
        if (awaitingActivityResult) return this
        val inventory = result.getOrNull() ?: return ProfileUninstall(
            pendingPackage = packageName,
            outcome = ProfileUninstallOutcome.UNCONFIRMED,
        )
        val outcome = if (inventory.isInstalled(packageName)) {
            ProfileUninstallOutcome.PRESENT
        } else {
            ProfileUninstallOutcome.REMOVED
        }
        return ProfileUninstall(outcome = outcome)
    }

    companion object {
        val Idle = ProfileUninstall()
        val Failed = ProfileUninstall(outcome = ProfileUninstallOutcome.FAILED)

        fun start(packageName: String) =
            ProfileUninstall(pendingPackage = packageName, awaitingActivityResult = true)
    }
}
