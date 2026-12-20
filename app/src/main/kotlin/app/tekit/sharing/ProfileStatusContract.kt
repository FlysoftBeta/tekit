package app.tekit.sharing

import app.tekit.protocol.Endpoints
import app.tekit.state.SharedPrimaryPreferences

internal const val PATH_PREFIX = "/preferences/"
internal const val STATUS_READER = "app.tekit.status.reader"
internal const val EXTRA_CONNECT_COMPANION = "app.tekit.status.connect_companion"
internal val STATUS_COLUMNS = arrayOf("auto_activation_preference", "vpn_switch_preference")

internal data class StatusGrant(val userId: Int, val token: String)

internal const val PAIRING_WINDOW_MS = 120_000L

internal enum class PrimarySharingView { Unavailable, Inactive, Pending, Shared }

internal data class OutgoingStatusGrant(val token: String, val deadlineMs: Long, val confirmed: Boolean) {
    fun acceptsQuery(nowMs: Long): Boolean = confirmed ||
        (deadlineMs >= nowMs && deadlineMs - nowMs in 1..PAIRING_WINDOW_MS)

    fun view(nowMs: Long, hasGrant: Boolean): PrimarySharingView = when {
        confirmed && hasGrant -> PrimarySharingView.Shared
        !confirmed && acceptsQuery(nowMs) -> PrimarySharingView.Pending
        else -> PrimarySharingView.Inactive
    }

    fun canDiscard(attemptToken: String): Boolean = token == attemptToken && !confirmed
}

internal class IncomingStatusApproval(private val uri: String) {
    fun canComplete(
        current: IncomingStatusApproval?,
        recordedUri: String?,
        verifyGrant: () -> Boolean,
        stillAccepting: () -> Boolean,
    ): Boolean = current === this && recordedUri == uri && verifyGrant() && stillAccepting()
}

internal inline fun acceptStatusGrant(tryAccept: () -> Boolean, discard: () -> Unit): StatusGrantAcceptance {
    var accepted = false
    try {
        accepted = tryAccept()
        return if (accepted) StatusGrantAcceptance.Accepted else StatusGrantAcceptance.Failed
    } finally {
        if (!accepted) discard()
    }
}

internal data class StatusPairingReceipt(val requestCode: Int, val token: String) {
    fun tokenFor(receivedRequestCode: Int): String? = token.takeIf { receivedRequestCode == requestCode }
}

private val grantPath = Regex("${PATH_PREFIX}([1-9][0-9]{0,4})/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})")

internal fun parseStatusGrantPath(encodedPath: String): StatusGrant? {
    val (user, token) = grantPath.matchEntire(encodedPath)?.destructured ?: return null
    val userId = user.toInt()
    return StatusGrant(userId, token).takeIf { validStatusUser(userId) }
}

internal fun validStatusUser(userId: Int): Boolean = userId in 0..(Int.MAX_VALUE / Endpoints.USER_ID_RANGE)

internal fun matchesStatusPeer(localUid: Int, callerUid: Int, expectedUser: Int): Boolean =
    localUid >= 0 && callerUid >= 0 && localUid / Endpoints.USER_ID_RANGE != expectedUser &&
        callerUid / Endpoints.USER_ID_RANGE == expectedUser &&
        callerUid % Endpoints.USER_ID_RANGE == localUid % Endpoints.USER_ID_RANGE

internal fun matchesLocalCompanionStatusCaller(localUid: Int, callerUid: Int): Boolean =
    localUid >= 0 && callerUid == localUid && localUid / Endpoints.USER_ID_RANGE == Endpoints.USER_ID

internal fun SharedPrimaryPreferences.encodeStatusValues(): LongArray =
    longArrayOf(if (autoActivation) 1L else 0L, if (vpnWanted) 1L else 0L)

internal fun decodeStatusValues(values: LongArray): SharedPrimaryPreferences? =
    if (values.size == 2) decodeStatusValues(values[0], values[1]) else null

internal fun decodeStatusValues(autoActivation: Long, vpnWanted: Long): SharedPrimaryPreferences? {
    if (autoActivation !in 0L..1L || vpnWanted !in 0L..1L) return null
    return SharedPrimaryPreferences(autoActivation == 1L, vpnWanted == 1L)
}

/** Blocks local reads before releasing the Android grant and keeps its URI if release fails. */
internal inline fun revokeStatusGrant(
    blockReads: () -> Boolean,
    release: () -> Unit,
    clearRecord: () -> Boolean,
): Boolean {
    if (!blockReads()) return false
    release()
    return clearRecord()
}
