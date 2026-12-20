package app.tekit.primary.bootstrap

import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest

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
            it == receipt.request && now < receipt.expiryMillis && PrimaryStartupRequest.matches(it, userId, versionCode)
        }
    }
}
