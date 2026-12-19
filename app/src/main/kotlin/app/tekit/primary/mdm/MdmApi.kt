package app.tekit.primary.mdm

import android.os.Build
import app.tekit.BuildConfig
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.TreeMap
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One signed OEM MDM request. [path] is appended to the origin base URL and [body] is the
 * form-encoded POST body. The headers are sent in the order the OEM SDK builds them.
 */
data class MdmRequest(
    val path: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
)

/**
 * Builds the OEM MDM SDK's signed V7 form requests from the current login state.
 *
 * The app sends these requests directly to the origin: there is no passthrough or MITM in this
 * path. The clock, salt, nonce and device id are injectable so the signature is testable without
 * Android.
 */
internal class MdmApi(
    private val appId: String = BuildConfig.MDM_SDK_APP_ID,
    private val appSecret: String = BuildConfig.MDM_SDK_APP_SECRET,
    private val groupId: String = BuildConfig.MDM_SDK_GROUP_ID,
    private val clock: () -> Long = System::currentTimeMillis,
    private val salt: () -> String = ::newSalt,
    private val nonce: () -> String = { UUID.randomUUID().toString() },
    private val deviceId: () -> String = { Build.MODEL },
) {
    /**
     * The whole application catalogue of the logged-in school and class.
     *
     * The reference SDK sends `userId` only when it is a positive number and never sends a package
     * filter: the V7 query already scopes the result on the server.
     */
    fun applicationList(login: IflyLoginState): MdmRequest {
        if (!login.loggedIn) {
            throw RpcException(ErrorCode.BAD_REQUEST, "OEM 登录态不可用")
        }
        val params = TreeMap<String, String>()
        params["classId"] = login.classId
        params["devId"] = deviceId()
        params["platformId"] = PLATFORM_ID
        params["schoolId"] = login.schoolId
        params["serviceDueFlag"] = SERVICE_DUE_FLAG
        if (login.userId.toLongOrNull()?.let { it > 0 } == true) {
            params["userId"] = login.userId
        }
        return form(APP_LIST_PATH, params)
    }

    /** Signs one form request the way the OEM SDK does. */
    internal fun form(path: String, params: TreeMap<String, String>): MdmRequest {
        if (appId.isBlank() || appSecret.isBlank() || groupId.isBlank()) {
            throw RpcException(ErrorCode.INTERNAL, "OEM MDM SDK 凭据未配置")
        }
        val timestamp = clock().toString()
        val json = params.toJson()
        // The SDK signs the lowercased source string, not the JSON it sends.
        val source = "param=$json&timeStamp=$timestamp".lowercase(Locale.ROOT)
        val requestSalt = salt()
        val sign = interleave(md5Hex((source + requestSalt).toByteArray(Charsets.UTF_8)), requestSalt)
        val encodedJson = URLEncoder.encode(json, Charsets.UTF_8.name())
        val body = "param=$encodedJson&sign=$sign&timeStamp=$timestamp"
        val requestNonce = nonce()
        val headers = listOf(
            "S-Auth-Nonce" to requestNonce,
            "S-Auth-Version" to "1",
            "S-Auth-Timestamp" to timestamp,
            "S-Auth-GroupId" to groupId,
            "User-Agent" to USER_AGENT,
            "S-SDK-Version" to SDK_VERSION,
            "S-Auth-Stage" to STAGE,
            "S-Auth-AppId" to appId,
            "S-Auth-Signature" to hmac(path, requestNonce, timestamp),
            "Content-Type" to FORM_CONTENT_TYPE,
        )
        return MdmRequest(
            path = path,
            headers = headers,
            body = body.toByteArray(Charsets.UTF_8),
        )
    }

    /** `Base64(HMAC-SHA256(appSecret, path|nonce|timestamp|appId))`. */
    private fun hmac(path: String, requestNonce: String, timestamp: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(appSecret.toByteArray(Charsets.UTF_8), HMAC_ALGORITHM))
        val message = "$path|$requestNonce|$timestamp|$appId"
        return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    private companion object {
        const val APP_LIST_PATH = "/mdm/dev/queryApplicationByConditionV7"
        const val PLATFORM_ID = "563542604814225408"
        const val SERVICE_DUE_FLAG = "0"
        const val STAGE = "RELEASE"
        const val SDK_VERSION = "1.0.6"
        const val USER_AGENT = "ShieldAndroidSDK"
        const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded"
        const val HMAC_ALGORITHM = "HmacSHA256"
    }
}

private const val SALT_LENGTH = 16
private const val SALT_UPPER_BOUND = 99_999_999

/** Two concatenated random numbers, right-padded to 16 digits with '0'. */
private fun newSalt(): String {
    val random = SecureRandom()
    val first = random.nextInt(SALT_UPPER_BOUND)
    val second = random.nextInt(SALT_UPPER_BOUND)
    return (first.toString() + second).padEnd(SALT_LENGTH, '0')
}

/** Compact fastjson-style JSON: natural TreeMap order, no spaces, only `\` and `"` escaped. */
private fun TreeMap<String, String>.toJson(): String =
    entries.joinToString(separator = ",", prefix = "{", postfix = "}") { (key, value) ->
        "\"${key.jsonEscape()}\":\"${value.jsonEscape()}\""
    }

private fun String.jsonEscape(): String = replace("\\", "\\\\").replace("\"", "\\\"")

/** 48 characters: `digest[2i]`, `salt[i]`, `digest[2i + 1]` for every salt character. */
private fun interleave(digest: String, requestSalt: String): String = buildString {
    for (index in requestSalt.indices) {
        append(digest[index * 2])
        append(requestSalt[index])
        append(digest[index * 2 + 1])
    }
}

private fun md5Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
