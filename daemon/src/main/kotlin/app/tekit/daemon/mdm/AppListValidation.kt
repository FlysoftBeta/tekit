package app.tekit.daemon.mdm

import app.tekit.protocol.AppListPayload
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * Checks of one application-list upload. The upload comes from another process, so the package
 * names that key the catalogue rows are checked here before the plan or the catalogue sees them,
 * and any violation rejects the whole request with [ErrorCode.BAD_REQUEST]. Every other field is the
 * OEM value as the App read it and is written unchanged.
 *
 * [keepPackages] is normalised: blank entries are dropped and duplicates removed. The self package
 * is not special here because the planner never plans a deletion of tekit itself.
 */
internal object AppListValidation {
    const val MAX_PACKAGE_NAME_LENGTH = 255

    private val PACKAGE_NAME = Regex("[A-Za-z0-9._]{1,$MAX_PACKAGE_NAME_LENGTH}")

    fun validate(payload: AppListPayload): AppListPayload {
        val seen = HashSet<String>(payload.dataList.size)
        payload.dataList.forEachIndexed { index, entry ->
            validatePackageName(entry.packageName, "app list entry $index")
            if (!seen.add(entry.packageName)) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "the app list contains more than one entry for ${entry.packageName}",
                )
            }
        }
        return payload.copy(keepPackages = normalizePackages(payload.keepPackages, "keepPackages"))
    }

    private fun normalizePackages(packages: List<String>, what: String): List<String> {
        val normalized = packages.filter { it.isNotBlank() }.distinct()
        normalized.forEach { validatePackageName(it, what) }
        return normalized
    }

    private fun validatePackageName(packageName: String, what: String) {
        if (!packageName.matches(PACKAGE_NAME)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "$what has an invalid package name '$packageName'",
            )
        }
    }
}
