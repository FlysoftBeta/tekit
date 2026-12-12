package app.tekit.daemon.mdm

import org.json.JSONArray
import org.json.JSONObject

/**
 * Applies the OEM application catalogue payload to mdmservice. The network request and signing live
 * outside this class; this is the deterministic row plan and write.
 */
internal object AppListSync {
    data class Result(
        val inserted: Int,
        val updated: Int,
        val deleted: Int,
    )

    fun apply(entries: JSONArray, keepPackages: Set<String>, deleteMissing: Boolean): Result {
        var written = 0
        val seen = mutableSetOf<String>()
        for (index in 0 until entries.length()) {
            val item = entries.optJSONObject(index) ?: continue
            val packageName = item.optString("packageName")
            if (packageName.isBlank()) continue
            val row = row(item)
            if (row == null) continue
            MdmStore.ensure(row)
            seen += packageName
            written++
        }
        if (!deleteMissing) return Result(written, 0, 0)
        val keep = keepPackages + seen + SelfRegistration.APP_PACKAGE
        var deleted = 0
        for (packageName in MdmStore.queryPackages()) {
            if (packageName in keep) continue
            MdmStore.remove(packageName)
            deleted++
        }
        return Result(written, 0, deleted)
    }

    private fun row(item: JSONObject): MdmStore.Row? {
        val packageName = item.optString("packageName")
        if (packageName.isBlank()) return null
        val versionCode = item.optInt("versionCode", 0)
        val versionName = item.optString("versionName").ifBlank { versionCode.toString() }
        return MdmStore.Row(
            appId = item.optLong("appId", 0L),
            name = item.optString("name").ifBlank { packageName },
            packageName = packageName,
            downloadUrl = item.optString("downloadUrl"),
            type = item.optInt("type", 0),
            size = item.optLong("size", 0L),
            versionCode = versionCode,
            versionName = versionName,
            signature = item.optString("appSignature"),
            md5 = item.optString("md5"),
            rating = item.optDouble("rating", 0.0).toFloat(),
        )
    }
}
