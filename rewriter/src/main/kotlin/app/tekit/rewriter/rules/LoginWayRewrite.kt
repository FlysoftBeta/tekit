package app.tekit.rewriter.rules

import app.tekit.rewriter.OriginResponse
import app.tekit.rewriter.RewriterRequest
import app.tekit.rewriter.RewriterResponse
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Forces the OEM login-way answer to use message login by setting `data.isMessageLogin` to 1. A
 * missing `data` or a null one becomes an object with that field.
 *
 * Only a POST answer with HTTP 200, an identity/gzip body within the rewrite limit and a JSON
 * object with an object, null or missing `data` is changed; every other answer is left untouched.
 * The payload `status` field is not consulted.
 */
object LoginWayRewrite {
    const val MAX_BODY_BYTES = JsonBodyRewrite.MAX_BODY_BYTES

    fun rewrite(request: RewriterRequest, response: OriginResponse): RewriterResponse? =
        JsonBodyRewrite.rewrite(request, response, "loginWayV3") { root ->
            val data = root["data"]
            val updated = when (data) {
                null, JsonNull -> buildJsonObject { put("isMessageLogin", JsonPrimitive(1)) }
                is JsonObject -> JsonObject(data + ("isMessageLogin" to JsonPrimitive(1)))
                else -> return@rewrite null
            }
            JsonObject(root + ("data" to updated))
        }
}
