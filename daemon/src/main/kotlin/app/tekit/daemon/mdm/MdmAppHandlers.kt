package app.tekit.daemon.mdm

import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HydrationState
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.MdmDisguise
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.OwnedRowWriteParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * `mdm.apps`, `mdm.rowWrite`, `mdm.rowDelete` and `mdm.ownedWrite`: the system-app store's view of
 * the catalogue and its row writes.
 *
 * `mdm.apps` pairs every distinct catalogue package with the version the App's package service
 * reports; tekit's own row is not part of the store listing. Neither write touches an installed
 * package: a row write only updates the catalogue, and a row delete only removes the store entry and
 * asks mdmservice to refresh when a row was actually removed.
 */
internal class MdmAppHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.MdmApps) { apps() }
        on(Methods.MdmRowWrite) { row -> writeRow(row) }
        on(Methods.MdmRowDelete) { params -> deleteRow(params.packageName) }
        on(Methods.MdmOwnedWrite) { params -> writeOwned(params) }
    }

    private fun apps(): MdmApps {
        val packages = runtime.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        val hydrating = runtime.hydration.state == HydrationState.HYDRATING
        val retained = if (hydrating) runtime.mdmCatalog.retainedCatalogue() else null
        val providerRows = try {
            runtime.mdmCatalog.queryAll()
        } catch (failure: RpcException) {
            if (hydrating && retained != null) {
                Log.w(
                    TAG,
                    "could not read the MDM catalogue during hydration; using the retained rows: " +
                        failure.describe(),
                    failure,
                )
                emptyList()
            } else {
                throw failure
            }
        }
        // The rows dehydrate deleted are candidates until the App restores the catalogue.
        val rows = if (retained != null) providerRows + retained else providerRows
        return MdmAppCatalog.apps(rows) { packageName ->
            installedVersion(packages, packageName)
        }
    }

    /**
     * The installed version of [packageName] including packages that are currently hidden for the
     * user; null means the package is not installed.
     */
    private fun installedVersion(packages: Packages, packageName: String): InstalledVersion? {
        val info = packages.installedPackageInfo(packageName) ?: return null
        return InstalledVersion(
            versionCode = info.longVersionCode.toInt(),
            versionName = info.versionName?.takeIf { it.isNotBlank() }
                ?: info.longVersionCode.toString(),
        )
    }

    private fun writeRow(row: MdmRow) {
        validateRow(row)
        if (row.packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit's row is written by the owned-row path, not by mdm.rowWrite",
            )
        }
        runtime.mdmCatalog.upsert(row)
    }

    private fun writeOwned(params: OwnedRowWriteParams) {
        for (row in params.rows) {
            validateRow(row)
            if (row.type != MdmDisguise.TYPE_TEKIT) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "owned row ${row.packageName} has type ${row.type}, expected ${MdmDisguise.TYPE_TEKIT}",
                )
            }
            runtime.mdmCatalog.upsert(row)
            if (row.packageName == Endpoints.APP_PACKAGE) {
                runtime.selfRow = row
                runtime.markSelfRegistered()
            }
        }
        if (params.whitelist) {
            runtime.settings.addInstallWhitelist(params.rows.map { it.packageName })
        }
        if (params.refresh) {
            runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        }
    }

    private fun validateRow(row: MdmRow) {
        if (row.packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (row.versionCode <= 0) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "version code ${row.versionCode} is not positive",
            )
        }
        if (row.size < 0) {
            throw RpcException(ErrorCode.BAD_REQUEST, "row size ${row.size} is negative")
        }
        if (!row.rating.isFinite()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "rating ${row.rating} is not finite")
        }
    }

    private fun deleteRow(packageName: String) {
        if (packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit's row is removed by the owned-row path or teardown, " +
                    "not by mdm.rowDelete",
            )
        }
        if (runtime.mdmCatalog.delete(packageName) > 0) {
            runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-mdm-apps"
    }
}

/** One installed package version as `mdm.apps` reports it. */
internal data class InstalledVersion(val versionCode: Int, val versionName: String)

/**
 * The pure `mdm.apps` view: catalogue rows folded to one per package and paired with the installed
 * version, if any.
 *
 * A package listed more than once keeps the row with the highest version code. Blank package names
 * and tekit itself are skipped. At most [MAX_APPS] packages are listed; [MdmApps.truncated] reports
 * whether the catalogue had more.
 */
internal object MdmAppCatalog {
    const val MAX_APPS = 1024

    fun apps(rows: List<MdmRow>, installed: (String) -> InstalledVersion?): MdmApps {
        val deduplicated = distinct(rows)
        val truncated = deduplicated.size > MAX_APPS
        val listed = if (truncated) deduplicated.subList(0, MAX_APPS) else deduplicated
        return MdmApps(
            apps = listed.map { row ->
                val version = installed(row.packageName)
                MdmApp(
                    row = row,
                    installedVersionCode = version?.versionCode,
                    installedVersionName = version?.versionName,
                )
            },
            truncated = truncated,
        )
    }

    /** The catalogue rows in provider order, one per package, the highest version code winning. */
    fun distinct(rows: List<MdmRow>): List<MdmRow> {
        val byPackage = LinkedHashMap<String, MdmRow>(rows.size)
        for (row in rows) {
            if (row.packageName.isBlank() || row.packageName == Endpoints.APP_PACKAGE) {
                continue
            }
            val current = byPackage[row.packageName]
            if (current == null || row.versionCode > current.versionCode) {
                byPackage[row.packageName] = row
            }
        }
        return byPackage.values.toList()
    }
}
