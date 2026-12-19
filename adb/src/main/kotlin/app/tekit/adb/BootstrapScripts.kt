package app.tekit.adb

import app.tekit.protocol.Endpoints

/** The whitespace-separated process ids printed by `pidof`. */
internal fun parsePids(text: String): List<Int> = text
    .split(WHITESPACE)
    .mapNotNull { it.toIntOrNull() }

/** Accepts the main user or any valid profile user id. */
internal fun requireValidUserId(userId: Int): Int {
    require(userId in Endpoints.USER_ID..Endpoints.MAX_USER_ID) {
        "the user id $userId is outside ${Endpoints.USER_ID}..${Endpoints.MAX_USER_ID}"
    }
    return userId
}

private val WHITESPACE = Regex("""\s+""")
