package app.tekit.daemon.system

import android.content.res.AssetFileDescriptor
import android.net.Uri
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads the OEM login state from `content://com.iflytek.iflylogin.userdata/cylogin.json`.
 *
 * The payload is external OEM data; [parseLoginState] normalises it.
 */
internal class IflyLogin(private val providers: ProviderClient) {
    fun read(): IflyLoginState {
        val uri = Uri.parse("content://${Endpoints.IFly_LOGIN_AUTHORITY}/cylogin.json")
        val descriptor = providers.withProvider(Endpoints.IFly_LOGIN_AUTHORITY) { provider ->
            providers.openAssetFile(provider, uri)
        }
        val payload = descriptor.use { readPayload(it) }
        return parseLoginState(payload.removePrefix(BOM))
    }

    private fun readPayload(descriptor: AssetFileDescriptor): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        try {
            descriptor.createInputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) {
                        break
                    }
                    output.write(buffer, 0, read)
                    if (output.size() > MAX_PAYLOAD_BYTES) {
                        throw RpcException(
                            ErrorCode.PROTOCOL,
                            "the login payload exceeds $MAX_PAYLOAD_BYTES bytes",
                        )
                    }
                }
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not read the login payload: ${failure.describe()}",
                failure,
            )
        }
        return String(output.toByteArray(), Charsets.UTF_8)
    }

    private companion object {
        const val BOM = "\uFEFF"
        const val READ_BUFFER_BYTES = 8 * 1024
        const val MAX_PAYLOAD_BYTES = 1024 * 1024
    }
}

/**
 * Normalises the login file into [IflyLoginState].
 *
 * The school and the class are in `userInfo.classInfo[0]`; the product line is `userInfo.grantType`. A missing, blank or `"0"` user id and a
 * missing school or class id all yield the empty "not logged in" state, because an MDM request is
 * scoped by all three. Anything that is not the expected JSON structure is PROTOCOL, so a malformed
 * file is not reported as logged out.
 */
internal fun parseLoginState(payload: String): IflyLoginState {
    val root = try {
        LOGIN_JSON.parseToJsonElement(payload)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the login payload is not JSON: ${failure.describe()}",
            failure,
        )
    }
    val userInfo = objectOrNull(objectOrNull(root, "the login payload")?.get("userInfo"), "userInfo")
    val classInfo = firstObject(userInfo?.get("classInfo"), "userInfo.classInfo")
    val userId = identifier(userInfo?.get("id"), "userInfo.id")
    val schoolId = identifier(classInfo?.get("schoolId"), "userInfo.classInfo[0].schoolId")
    val classId = identifier(classInfo?.get("id"), "userInfo.classInfo[0].id")
    val grantType = identifier(userInfo?.get("grantType"), "userInfo.grantType")
    if (userId.isEmpty() || userId == "0" || schoolId.isEmpty() || classId.isEmpty()) {
        return IflyLoginState()
    }
    return IflyLoginState(userId = userId, schoolId = schoolId, classId = classId, grantType = grantType)
}

private val LOGIN_JSON = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private fun objectOrNull(value: JsonElement?, path: String): JsonObject? = when (value) {
    null, JsonNull -> null
    is JsonObject -> value
    else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a JSON object")
}

private fun firstObject(value: JsonElement?, path: String): JsonObject? = when (value) {
    null, JsonNull -> null
    is JsonArray -> objectOrNull(value.firstOrNull(), "$path[0]")
    else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a JSON array")
}

private fun identifier(value: JsonElement?, path: String): String = when (value) {
    null, JsonNull -> ""
    is JsonPrimitive -> value.content.trim()
    else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a string or number")
}
