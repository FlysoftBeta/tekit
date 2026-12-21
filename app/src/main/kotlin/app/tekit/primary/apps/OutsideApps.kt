package app.tekit.primary.apps

import app.tekit.ipc.DaemonClient
import app.tekit.protocol.Endpoints
import app.tekit.protocol.InstalledPackageVersion
import app.tekit.protocol.MdmApps
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageVersionsParams
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.InstallClaim

internal data class PackageVersion(val name: String, val code: Long)

internal data class OutsideApp(
    val packageName: String,
    val label: String,
    val hasRegistration: Boolean?,
    val installation: OutsideInstallObservation,
    val trackedInstall: Boolean,
    val installPending: Boolean,
) {
    val canUninstall: Boolean
        get() = trackedInstall || (hasRegistration == true && installation is OutsideInstallObservation.Installed)
}

internal fun AppState.outsideAppPackages(): Set<String> = buildSet {
    addAll(managedApps)
    addAll(mdmScope)
    for (claim in installClaims) add(claim.packageName)
}

internal fun String.isOutsidePackageName(): Boolean = isNotBlank() && this != Endpoints.APP_PACKAGE

/** Catalogue rows and supplemental Main User observations from the same refresh. */
internal class MainUserCatalogue(
    private val catalogueResult: Result<MdmApps>,
    private val outsideVersions: Map<String, InstalledPackageVersion?> = emptyMap(),
) {
    val catalogue: MdmApps? get() = catalogueResult.getOrNull()
    val catalogueFailure: Throwable? get() = catalogueResult.exceptionOrNull()
    val entries = catalogue?.apps.orEmpty().associateBy { it.row.packageName }

    fun observeOutsideInstall(packageName: String): OutsideInstallObservation {
        val entry = entries[packageName] ?: return outsideVersions.observeOutsideInstall(packageName)
        val code = entry.installedVersionCode ?: return OutsideInstallObservation.Absent
        return OutsideInstallObservation.Installed(PackageVersion(entry.installedVersionName.orEmpty(), code))
    }

    fun confirmedClaims(claims: List<InstallClaim>): Set<InstallClaim> = claims.filterTo(mutableSetOf()) { claim ->
        val observation = observeOutsideInstall(claim.packageName)
        claim.packageName.isOutsidePackageName() &&
            observation is OutsideInstallObservation.Installed && observation.version.code == claim.versionCode.toLong()
    }
}

/** Local state identifies packages to show. Main User readback supplies their installation facts. */
internal fun outsideAppsOf(readback: MainUserCatalogue?, state: AppState): List<OutsideApp> {
    val pending = state.installClaims.mapTo(mutableSetOf()) { it.packageName }
    val managed = state.managedApps.toSet()
    return state.outsideAppPackages()
        .filter(String::isOutsidePackageName)
        .map { packageName ->
            val entry = readback?.entries?.get(packageName)
            val installPending = packageName in pending
            OutsideApp(
                packageName = packageName,
                label = entry?.row?.name?.takeIf(String::isNotBlank) ?: packageName,
                hasRegistration = when {
                    entry != null -> true
                    readback?.catalogue?.truncated == false -> false
                    else -> null
                },
                installation = readback?.observeOutsideInstall(packageName) ?: OutsideInstallObservation.Unknown,
                trackedInstall = packageName in managed || installPending,
                installPending = installPending,
            )
        }
        .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
}

internal suspend fun DaemonClient.observeOutsideInstall(packageName: String): OutsideInstallObservation {
    if (!packageName.isOutsidePackageName()) return OutsideInstallObservation.Unknown
    val versions = readPackageVersions(listOf(packageName))
    return if (isAvailable()) versions.observeOutsideInstall(packageName) else OutsideInstallObservation.Unknown
}

/** An omitted package, including one from a failed request, has an unknown installed version. */
internal suspend fun DaemonClient.readPackageVersions(
    packageNames: List<String>,
): Map<String, InstalledPackageVersion?> =
    try {
        call(Methods.PackageVersions, PackageVersionsParams(packageNames)).versions.filterKeys { it in packageNames }
    } catch (_: RpcException) {
        emptyMap()
    }

private fun Map<String, InstalledPackageVersion?>.observeOutsideInstall(
    packageName: String,
): OutsideInstallObservation {
    val version = this[packageName]
    return when {
        version != null -> OutsideInstallObservation.Installed(PackageVersion(version.versionName, version.versionCode))
        containsKey(packageName) -> OutsideInstallObservation.Absent
        else -> OutsideInstallObservation.Unknown
    }
}

internal sealed interface OutsideInstallObservation {
    data object Unknown : OutsideInstallObservation
    data object Absent : OutsideInstallObservation
    data class Installed(val version: PackageVersion) : OutsideInstallObservation
}

internal fun requireOutsideRegistrationVersion(
    observation: OutsideInstallObservation,
    targetVersion: Int,
    acceptUnknownVersion: Boolean,
) {
    when (observation) {
        OutsideInstallObservation.Absent -> Unit
        OutsideInstallObservation.Unknown -> {
            if (!acceptUnknownVersion) throw ConfirmUnknownOutsideVersion()
        }
        is OutsideInstallObservation.Installed -> {
            if (observation.version.code != targetVersion.toLong()) {
                throw InstallPackageException(
                    "域外已安装版本 ${observation.version.code}，安装包版本为 $targetVersion。" +
                        "登记会导致目录与已安装应用的版本失配。",
                )
            }
        }
    }
}

internal class ConfirmUnknownOutsideVersion : Exception()
