package app.tekit.daemon.mdm

import android.net.Uri
import app.tekit.daemon.core.ProviderClient
import org.json.JSONObject

/**
 * Reads the OEM login state from its provider on every call. The daemon keeps no copy, so a user
 * switch is visible immediately.
 */
internal object IflyLogin {
    private const val AUTHORITY = "com.iflytek.iflylogin.userdata"
    private const val URI = "content://$AUTHORITY/cylogin.json"

    data class State(
        val loggedIn: Boolean,
        val userId: String,
        val schoolId: String,
        val classId: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("loggedIn", loggedIn)
            put("userId", userId)
            put("schoolId", schoolId)
            put("classId", classId)
        }
    }

    fun read(): State {
        val text = ProviderClient.withProvider(AUTHORITY) { provider ->
            ProviderClient.openAsset(provider, Uri.parse(URI)).use { descriptor ->
                descriptor.createInputStream().bufferedReader().use { it.readText() }
            }
        }
        return parse(text)
    }

    fun parse(text: String): State {
        val root = try {
            JSONObject(text)
        } catch (failure: Exception) {
            throw IllegalArgumentException("login payload is not JSON", failure)
        }
        val user = root.optJSONObject("userInfo")
        val classes = user?.optJSONArray("classInfo")
        val first = classes?.optJSONObject(0)
        val userId = user?.optString("id").orEmpty()
        val schoolId = first?.optString("schoolId").orEmpty()
        val classId = first?.optString("id").orEmpty()
        val loggedIn = userId.isNotBlank() && userId != "0" &&
            schoolId.isNotBlank() && classId.isNotBlank()
        return State(loggedIn, userId, schoolId, classId)
    }
}
