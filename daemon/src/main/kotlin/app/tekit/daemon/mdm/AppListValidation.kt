package app.tekit.daemon.mdm

import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * Strict bounds of one application-list upload. The upload is untrusted input from another process:
 * every listed package, version and digest is checked here before the plan or the catalogue sees it,
 * and any violation rejects the whole request with [ErrorCode.BAD_REQUEST].
 *
 * [keepPackages] and [scope] are normalised: blank entries are dropped and duplicates removed. The
 * self package is removed from [scope] because tekit's own row is never subject to application-list
 * deletion; every other scope package must be a valid Android package name.
 */
internal object AppListValidation {
    const val MAX_ENTRIES = 1024
    const val MAX_PACKAGE_NAME_LENGTH = 255

    private val PACKAGE_NAME = Regex("[A-Za-z0-9._]{1,$MAX_PACKAGE_NAME_LENGTH}")
    private val HEX_32 = Regex("[0-9a-f]{32}")

    fun validate(payload: AppListPayload): AppListPayload {
        if (payload.dataList.size > MAX_ENTRIES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the app list has ${payload.dataList.size} entries, the limit is $MAX_ENTRIES",
            )
        }
        val seen = HashSet<String>(payload.dataList.size)
        payload.dataList.forEachIndexed { index, entry ->
            validateEntry(index, entry)
            if (!seen.add(entry.packageName)) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "the app list contains more than one entry for ${entry.packageName}",
                )
            }
        }
        return payload.copy(
            keepPackages = normalizePackages(payload.keepPackages, "keepPackages"),
            scope = normalizePackages(payload.scope, "scope")
                .filterNot { it == Endpoints.APP_PACKAGE },
        )
    }

    private fun validateEntry(index: Int, entry: AppListEntry) {
        validatePackageName(entry.packageName, "app list entry $index")
        if (entry.versionCode <= 0) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app list entry $index (${entry.packageName}) has version code ${entry.versionCode}",
            )
        }
        if (entry.size < 0) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app list entry $index (${entry.packageName}) has size ${entry.size}",
            )
        }
        if (!entry.rating.isFinite() || !entry.rating.toFloat().isFinite()) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app list entry $index (${entry.packageName}) has a rating that is not a finite Float",
            )
        }
        if (!entry.md5.matches(HEX_32)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app list entry $index (${entry.packageName}) has an invalid md5 ${entry.md5}",
            )
        }
        if (!entry.signature.matches(HEX_32)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app list entry $index (${entry.packageName}) has an invalid signature ${entry.signature}",
            )
        }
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
