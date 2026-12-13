package app.tekit.adb

import app.tekit.protocol.Endpoints

/**
 * The values of the self `APP_INFO` row. Every value except the version name is a fixed number, a
 * hex string or a URL, so it never needs shell quoting; the version name comes from the APK and
 * may contain spaces.
 */
internal data class SelfRow(
    val appId: Long,
    val name: String,
    val packageName: String,
    val downloadUrl: String,
    val type: Int,
    val size: Long,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val rating: Float,
)

/**
 * Builds the single Adb shell command that inserts or updates the self `APP_INFO` row.
 *
 * The command is typed on the vendor engineering-mode `Adb shell` page and executed there as
 * uid 1000, which is the only identity that passes the provider's signature permission. The
 * bootstrap helper itself never opens the provider and never runs `content` through
 * `ProcessBuilder` (that would run as uid 2000 and be rejected).
 */
internal object SelfRowCommand {
    private const val CONTENT = "/system/bin/content"
    private const val URI = "content://${Endpoints.MDM_SERVICE_APP_INFO_AUTHORITY}/policy"
    private const val SELECTION = "PACKAGE_NAME='${Endpoints.APP_PACKAGE}'"
    private const val NAME = "tekit"
    private const val TYPE = 0
    private const val RATING = 5.0f

    fun fromApk(metadata: ApkMetadata): SelfRow = SelfRow(
        appId = Endpoints.SELF_APP_ID,
        name = NAME,
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = "${Endpoints.SELF_DOWNLOAD_PREFIX}${metadata.md5}.apk",
        type = TYPE,
        size = metadata.size,
        versionCode = metadata.versionCode,
        versionName = metadata.versionName,
        signature = metadata.signature,
        md5 = metadata.md5,
        rating = RATING,
    )

    /** Reads the row key only; the full row is not needed to decide between update and insert. */
    fun query(): String =
        "$CONTENT query --uri $URI --projection PACKAGE_NAME --where \"$SELECTION\""

    fun update(row: SelfRow): String =
        "$CONTENT update --uri $URI ${binds(row)} --where \"$SELECTION\""

    fun insert(row: SelfRow): String = "$CONTENT insert --uri $URI ${binds(row)}"

    /**
     * The one command entered on the engineering-mode page: run the query, update when it finds the
     * row, insert otherwise. The `if` shape is fixed; the caller passes the whole string to the
     * session as-is.
     */
    fun full(row: SelfRow): String {
        val queryCommand = query()
        val updateCommand = update(row)
        val insertCommand = insert(row)
        return "if $queryCommand | grep -q ${Endpoints.APP_PACKAGE}; " +
            "then $updateCommand; else $insertCommand; fi"
    }

    private fun binds(row: SelfRow): String = listOf(
        "appId:l:${row.appId}",
        "name:s:${row.name}",
        "packageName:s:${row.packageName}",
        "downloadUrl:s:${row.downloadUrl}",
        "type:i:${row.type}",
        "size:l:${row.size}",
        "versionCode:i:${row.versionCode}",
        "versionName:s:${row.versionName}",
        "appSignature:s:${row.signature}",
        "md5:s:${row.md5}",
        "rating:f:${row.rating}",
    ).joinToString(" ") { "--bind ${quote(it)}" }

    private val SAFE_VALUE = Regex("[A-Za-z0-9_./:@+-]+")

    /**
     * Quotes one `--bind` argument when the Adb shell could split or expand it. The content CLI
     * receives the argument after the shell has removed the quotes, so the value stays one token
     * even when the version name contains spaces.
     */
    private fun quote(value: String): String {
        if (SAFE_VALUE.matches(value)) return value
        return buildString(value.length + 2) {
            append('"')
            value.forEach { character ->
                when (character) {
                    '\\', '"', '$', '`' -> append('\\')
                }
                append(character)
            }
            append('"')
        }
    }
}
