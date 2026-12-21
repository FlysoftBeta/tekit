package app.tekit.primary.mdm

import app.tekit.primary.PrimaryDaemonSession
import app.tekit.primary.PrimaryState
import app.tekit.primary.apps.InstallPackageException
import app.tekit.primary.apps.PackageOperations
import app.tekit.primary.apps.PreparedInstall
import app.tekit.primary.apps.observeOutsideInstall
import app.tekit.primary.apps.persistPackageChange
import app.tekit.primary.apps.requireOutsideRegistrationVersion
import app.tekit.primary.apps.toMdmRow
import app.tekit.primary.apps.withPackage
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** Changes Outside Apps registrations in the OEM catalogue and maintains their tracked scope. */
internal class PrimaryCatalogue(
    private val record: PrimaryState,
    private val daemonSession: PrimaryDaemonSession,
) {
    suspend fun registerOutside(prepared: PreparedInstall, acceptUnknownVersion: Boolean) {
        val daemon = daemonSession.requireReadyClient()
        PackageOperations.withLock {
            prepared.requireOutsideCompatible()
            val row = prepared.base.toMdmRow()
            val observation = daemon.observeOutsideInstall(row.packageName)
            if (!daemon.isAvailable()) throw RpcException(ErrorCode.DISCONNECTED, "daemon session changed")
            requireOutsideRegistrationVersion(observation, row.versionCode, acceptUnknownVersion)
            val wasScoped = row.packageName in record.state.mdmScope
            record.persistPackageChange("无法保存域外目录登记范围") { state ->
                state.copy(mdmScope = state.mdmScope.withPackage(row.packageName))
            }
            try {
                daemon.call(Methods.MdmRowWrite, row)
            } catch (failure: RpcException) {
                if (!wasScoped && !failure.code.mayHaveExecuted) {
                    record.persistPackageChange("域外目录登记失败（${failure.describe()}），无法撤销本地登记范围") { state ->
                        state.copy(mdmScope = state.mdmScope - row.packageName)
                    }
                }
                throw failure
            }
        }
    }

    suspend fun deleteOutsideRegistration(packageName: String) {
        val daemon = daemonSession.requireReadyClient()
        PackageOperations.withLock {
            daemon.call(Methods.MdmRowDelete, PackageParams(packageName))
            record.persistPackageChange("域外目录已删除，但无法清除本地登记范围") { state ->
                state.copy(mdmScope = state.mdmScope - packageName)
            }
        }
    }
}

internal sealed interface OutsideRegistrationDeletionFailure {
    data class Failed(val detail: String) : OutsideRegistrationDeletionFailure
    data class Unconfirmed(val detail: String) : OutsideRegistrationDeletionFailure
    data class RecordWriteFailed(val detail: String) : OutsideRegistrationDeletionFailure
}

internal fun outsideRegistrationDeletionFailure(failure: Exception): OutsideRegistrationDeletionFailure = when {
    failure is InstallPackageException ->
        OutsideRegistrationDeletionFailure.RecordWriteFailed(failure.message ?: failure.describe())
    failure is RpcException && failure.code.mayHaveExecuted ->
        OutsideRegistrationDeletionFailure.Unconfirmed(failure.describe())
    else -> OutsideRegistrationDeletionFailure.Failed(failure.describe())
}
