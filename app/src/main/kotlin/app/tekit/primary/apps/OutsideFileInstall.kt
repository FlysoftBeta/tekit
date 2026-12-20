package app.tekit.primary.apps

import app.tekit.protocol.RpcException

internal sealed interface OutsideFileInstallResult {
    data class Installed(val restartDevice: Boolean, val recordWarning: String? = null) : OutsideFileInstallResult
    data class Pending(val failure: RpcException) : OutsideFileInstallResult
}

internal suspend fun installOutsideFile(
    packageName: String,
    current: PackageVersion?,
    alwaysRunApps: () -> List<String>,
    install: suspend () -> Unit,
): OutsideFileInstallResult {
    val recordWarning = try {
        install()
        null
    } catch (failure: OutsideInstallRecordException) {
        failure.message
    } catch (failure: RpcException) {
        if (!InstallClaimPolicy.survives(failure.code)) throw failure
        return OutsideFileInstallResult.Pending(failure)
    }
    return OutsideFileInstallResult.Installed(current != null && packageName in alwaysRunApps(), recordWarning)
}
