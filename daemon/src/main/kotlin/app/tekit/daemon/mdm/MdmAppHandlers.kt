package app.tekit.daemon.mdm

import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * `mdm.apps`, `mdm.rowWrite` and `mdm.rowDelete`: the system-app store's view of the catalogue and
 * its single-row writes.
 *
 * `mdm.apps` pairs every distinct catalogue package with the version installed in the main user;
 * tekit's own row is not part of the store listing. Neither write touches an installed package: a
 * row write only updates the catalogue and asks mdmservice to refresh, and a row delete removes
 * the store entry and asks mdmservice to refresh when a row was actually removed.
 */
internal class MdmAppHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.MdmApps) { apps() }
        on(Methods.MdmRowWrite) { row -> writeRow(row) }
        on(Methods.MdmRowDelete) { params -> deleteRow(params.packageName) }
    }

    private fun apps(): MdmApps {
        val packages = runtime.mainScope.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        return MdmAppCatalog.apps(runtime.mdmCatalog.queryAll()) { packageName ->
            installedVersion(packages, packageName)
        }
    }

    /** The installed version of [packageName]; an absent package counts as not installed. */
    private fun installedVersion(packages: Packages, packageName: String): InstalledVersion? {
        val info = try {
            packages.getPackageInfo(packageName, 0)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) {
                return null
            }
            throw failure
        }
        return InstalledVersion(
            versionCode = info.longVersionCode.toInt(),
            versionName = info.versionName?.takeIf { it.isNotBlank() }
                ?: info.longVersionCode.toString(),
        )
    }

    private fun writeRow(row: MdmRow) {
        if (row.packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (row.packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit's row is written by the self row, not by mdm.rowWrite",
            )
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
        rowOperations().write(row)
    }

    private fun deleteRow(packageName: String) {
        if (packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit's row is removed by the self row or companion.remove, " +
                    "not by mdm.rowDelete",
            )
        }
        rowOperations().delete(packageName)
    }

    private fun rowOperations(): MdmRowOperations = MdmRowOperations(
        upsertRow = { row -> runtime.mdmCatalog.upsert(row) },
        deleteRows = { packageName -> runtime.mdmCatalog.delete(packageName) },
        refresh = { runtime.mdmCatalog.sendRefreshBroadcast(runtime.system) },
    )
}

/**
 * The MDM catalogue row-write composition: the provider write or delete, followed by the explicit
 * catalogue refresh. A row write always refreshes; a row delete refreshes only when it removed a
 * row.
 */
internal class MdmRowOperations(
    private val upsertRow: (MdmRow) -> Unit,
    private val deleteRows: (String) -> Int,
    private val refresh: () -> Unit,
) {
    fun write(row: MdmRow) {
        upsertRow(row)
        refresh()
    }

    fun delete(packageName: String): Int {
        val removed = deleteRows(packageName)
        if (removed > 0) {
            refresh()
        }
        return removed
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
