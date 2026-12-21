package app.tekit.protocol

import java.util.UUID

/** Creates and validates the request sent by Bootstrap to Primary and echoed in its startup receipt. */
object PrimaryStartupRequest {
    fun newToken(userId: Int, productVersion: String): String {
        require(userId in USER_IDS) { "invalid Primary work profile user ID $userId" }
        require(PRODUCT_VERSION.matches(productVersion)) { "invalid Primary product version $productVersion" }
        return UUID.randomUUID().toString() + targetSuffix(userId, productVersion)
    }

    fun matches(token: String, userId: Int, productVersion: String): Boolean {
        if (userId !in USER_IDS || !PRODUCT_VERSION.matches(productVersion)) return false
        val target = targetSuffix(userId, productVersion)
        return token.length == UUID_LENGTH + target.length &&
            token.endsWith(target) && UUID_V4.matches(token.substring(0, UUID_LENGTH))
    }

    private fun targetSuffix(userId: Int, productVersion: String) = ":$userId:$productVersion"

    private val USER_IDS = 1..Endpoints.MAX_USER_ID
    private val PRODUCT_VERSION = Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
    private const val UUID_LENGTH = 36
    private val UUID_V4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
}
