package app.tekit.daemon.system

import android.content.res.AssetFileDescriptor
import android.net.Uri
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Reads the OEM login state from `content://com.iflytek.iflylogin.userdata/cylogin.json`.
 *
 * The payload is external OEM data: its numeric/string ids are normalised to strings here, and
 * missing fields mean "not logged in". Anything that is not the expected JSON structure is
 * PROTOCOL, because an App that acts on a malformed login would send requests with the wrong
 * identity.
 */
internal class IflyLogin(private val providers: ProviderClient) {
    fun read(): IflyLoginState {
        val uri = Uri.parse("content://${Endpoints.IFly_LOGIN_AUTHORITY}/cylogin.json")
        val descriptor = providers.withProvider(Endpoints.IFly_LOGIN_AUTHORITY) { provider ->
            providers.openAssetFile(provider, uri)
        }
        val payload = descriptor.use { readPayload(it) }
        return parse(payload.removePrefix(BOM))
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

    private fun parse(payload: String): IflyLoginState {
        val root = try {
            JSONObject(payload)
        } catch (failure: JSONException) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "the login payload is not a JSON object: ${failure.describe()}",
                failure,
            )
        }
        val userInfo = objectOrNull(root.opt("userInfo"), "userInfo")
        val classInfo = firstObject(root.opt("classInfo"), "classInfo")
        return IflyLoginState(
            userId = identifier(userInfo?.opt("id"), "userInfo.id"),
            schoolId = identifier(classInfo?.opt("schoolId"), "classInfo[0].schoolId"),
            classId = identifier(classInfo?.opt("id"), "classInfo[0].id"),
        )
    }

    private fun objectOrNull(value: Any?, path: String): JSONObject? = when {
        value == null || value === JSONObject.NULL -> null
        value is JSONObject -> value
        else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a JSON object")
    }

    private fun firstObject(value: Any?, path: String): JSONObject? = when {
        value == null || value === JSONObject.NULL -> null
        value is JSONArray -> if (value.length() == 0) {
            null
        } else {
            objectOrNull(value.opt(0), "$path[0]")
        }
        else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a JSON array")
    }

    private fun identifier(value: Any?, path: String): String = when (value) {
        null, JSONObject.NULL -> ""
        is String -> value.trim()
        is Byte, is Short, is Int, is Long -> value.toString()
        is Number -> {
            val asLong = value.toLong()
            if (value.toDouble() == asLong.toDouble()) asLong.toString() else value.toString()
        }
        else -> throw RpcException(ErrorCode.PROTOCOL, "$path is not a string or number")
    }

    private companion object {
        const val BOM = "\uFEFF"
        const val READ_BUFFER_BYTES = 8 * 1024
        const val MAX_PAYLOAD_BYTES = 1024 * 1024
    }
}
