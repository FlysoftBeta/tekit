package app.tekit.protocol

import java.util.UUID

/** Creates and validates the request sent by Bootstrap to Primary and echoed in its startup receipt. */
object PrimaryStartupRequest {
    fun newToken(userId: Int, versionCode: Int): String {
        require(userId in USER_IDS) { "invalid Primary work profile user ID $userId" }
        require(versionCode in VERSION_CODES) { "invalid Primary version code $versionCode" }
        return UUID.randomUUID().toString() + targetSuffix(userId, versionCode)
    }

    fun matches(token: String, userId: Int, versionCode: Int): Boolean {
        if (userId !in USER_IDS || versionCode !in VERSION_CODES) return false
        val target = targetSuffix(userId, versionCode)
        return token.length == UUID_LENGTH + target.length &&
            token.endsWith(target) && UUID_V4.matches(token.substring(0, UUID_LENGTH))
    }

    private fun targetSuffix(userId: Int, versionCode: Int) = ":$userId:$versionCode"

    private val USER_IDS = 1..Endpoints.MAX_USER_ID
    private val VERSION_CODES = 1..Int.MAX_VALUE
    private const val UUID_LENGTH = 36
    private val UUID_V4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
}
