package app.tekit.primary.bootstrap

import app.tekit.protocol.Endpoints

/** An in-memory record that the requested Primary page reached its ready state. */
internal object PrimaryStartupReceipt {
    private data class Receipt(val request: String, val expiryMillis: Long)

    @Volatile
    private var ready: Receipt? = null

    fun publish(request: String, now: Long) {
        if (ready?.request != request) {
            ready = Receipt(request, now + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS)
        }
    }

    fun read(request: String?, userId: Int, versionCode: Int, now: Long): String? {
        val receipt = ready ?: return null
        return request?.takeIf {
            it == receipt.request && now < receipt.expiryMillis && matches(it, userId, versionCode)
        }
    }

    fun matches(request: String, userId: Int, versionCode: Int): Boolean {
        if (userId !in 1..Endpoints.MAX_USER_ID || versionCode <= 0) return false
        val target = ":$userId:$versionCode"
        return request.length == TOKEN_LENGTH + target.length &&
            request.endsWith(target) && TOKEN.matches(request.substring(0, TOKEN_LENGTH))
    }

    private const val TOKEN_LENGTH = 36
    private val TOKEN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
}
