package app.tekit.daemon.core

import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LauncherAppRow
import app.tekit.protocol.LauncherEnsureResult
import app.tekit.protocol.RpcException

/**
 * Writes the OEM launcher's per-user `mdm_appInfo` table through the launcher-UID helper.
 *
 * The App supplies the full managed list after a login-user switch and one row after an app is
 * installed; those rows are hidden from that user's desktop. Removal is by package name across
 * every user because a package that is gone must disappear from all of them.
 */
internal class LauncherOperations(private val helpers: HelperClient) {
    suspend fun ensure(userId: String, apps: List<LauncherAppRow>): LauncherEnsureResult {
        if (userId.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the launcher user id is blank")
        }
        apps.forEachIndexed { index, app ->
            if (app.packageName.isBlank()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "launcher row $index has no package name")
            }
        }
        val duplicate = apps.groupingBy { it.packageName }.eachCount().entries.firstOrNull { it.value > 1 }
        if (duplicate != null) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the launcher app list contains ${duplicate.value} rows for ${duplicate.key}",
            )
        }
        if (apps.isEmpty()) {
            return LauncherEnsureResult(inserted = 0, updated = 0)
        }
        return helpers.launcherEnsure(userId, apps)
    }

    /**
     * Deletes the package's rows for every user. A missing launcher package or database means there
     * is nothing to delete; a temporarily unavailable helper propagates so the App retries.
     */
    suspend fun remove(packageName: String): Int {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (!launcherInstalled()) {
            return 0
        }
        return try {
            helpers.launcherRemove(packageName)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) {
                0
            } else {
                throw failure
            }
        }
    }

    private fun launcherInstalled(): Boolean = try {
        Framework.packageUid(Endpoints.LAUNCHER_PACKAGE, Endpoints.USER_ID)
        true
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) {
            false
        } else {
            throw failure
        }
    }
}
