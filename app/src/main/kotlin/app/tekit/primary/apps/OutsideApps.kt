package app.tekit.primary.apps

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.state.AppState

internal data class PackageVersion(val name: String, val code: Long)

internal data class OutsideApp(
    val packageName: String,
    val catalogue: MdmApp?,
    val hasRegistration: Boolean?,
    val trackedInstall: Boolean,
    val installPending: Boolean,
) {
    val label: String get() = catalogue?.row?.name?.takeIf(String::isNotBlank) ?: packageName
}

internal fun AppState.outsideAppPackages(): Set<String> = buildSet {
    addAll(managedApps)
    addAll(mdmScope)
    for (claim in installClaims) add(claim.packageName)
}

/** Local state identifies packages to show. Installation facts come from the main-user catalogue. */
internal fun outsideAppsOf(catalogue: MdmApps?, state: AppState): List<OutsideApp> {
    val entries = catalogue?.apps.orEmpty().associateBy { it.row.packageName }
    val pending = state.installClaims.mapTo(mutableSetOf()) { it.packageName }
    val managed = state.managedApps.toSet()
    return state.outsideAppPackages()
        .filter { it.isNotBlank() && it != Endpoints.APP_PACKAGE }
        .map { packageName ->
            val entry = entries[packageName]
            val installPending = packageName in pending
            OutsideApp(
                packageName = packageName,
                catalogue = entry,
                hasRegistration = when {
                    entry != null -> true
                    catalogue == null || catalogue.truncated -> null
                    else -> false
                },
                trackedInstall = packageName in managed || installPending,
                installPending = installPending,
            )
        }
        .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
}

/** An existing catalogue entry supplies the main user's installed-version facts. */
internal fun MdmApps?.observeOutsideInstall(packageName: String): OutsideInstallObservation {
    val entry = this?.apps?.firstOrNull { it.row.packageName == packageName }
        ?: return OutsideInstallObservation.Unknown
    val code = entry.installedVersionCode?.toLong() ?: return OutsideInstallObservation.Absent
    return OutsideInstallObservation.Installed(PackageVersion(entry.installedVersionName ?: code.toString(), code))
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
