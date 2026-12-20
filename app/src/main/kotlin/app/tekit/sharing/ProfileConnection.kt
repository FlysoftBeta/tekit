package app.tekit.sharing

import android.content.Context
import app.tekit.RuntimeRole
import app.tekit.vpn.VpnProcessMode
import java.io.Closeable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Installs this process's profile connection and exposes Primary's bridge entry points. */
internal object ProfileConnection {
    @Volatile
    private var primary: PrimaryProfileConnection? = null
    private val mutableCompanionSessionId = MutableStateFlow<Long?>(null)

    /** Identifies the live Companion peer in Primary, or null while disconnected. */
    val companionSessionId: StateFlow<Long?> = mutableCompanionSessionId.asStateFlow()

    @Synchronized
    fun install(context: Context, role: RuntimeRole) {
        check(VpnProcessMode.current == VpnProcessMode.DISABLED)
        val appContext = context.applicationContext
        val access = ProfileStatusAccess(appContext)

        when (role) {
            RuntimeRole.PRIMARY -> {
                val connection = PrimaryProfileConnection(appContext, access, mutableCompanionSessionId)
                VpnProcessMode.installCore(connection)
                primary = connection
                connection.monitor()
            }
            RuntimeRole.COMPANION -> {
                val connection = CompanionProfileConnection(appContext, access)
                VpnProcessMode.installForwarder(connection)
                connection.monitor()
            }
            RuntimeRole.UNSUPPORTED -> error("Cannot install a profile connection for an unsupported role")
        }
    }

    /** Serves an authorized Primary bridge call under the Companion's original Binder identity. */
    fun syncCompanion(connectionId: String, nonce: String, companion: ICompanionEndpoint): String? =
        primary?.syncCompanion(connectionId, nonce, companion)

    fun hasActiveCompanion(connectionId: String, nonce: String): Boolean =
        primary?.hasActiveCompanion(connectionId, nonce) == true
}

internal inline fun profileConnectionActive(
    connectionId: String,
    authorizedConnectionId: () -> String?,
): Boolean = runCatching { authorizedConnectionId() == connectionId }.getOrDefault(false)

internal fun closeTunDescriptor(descriptor: Closeable) {
    try {
        descriptor.close()
    } catch (_: Exception) {
        // A failed close must still let the publication release its owner lookup.
    }
}

internal fun profileResponseFresh(lastResponseAt: Long, now: Long): Boolean =
    now - lastResponseAt < SESSION_TIMEOUT_MS

internal const val CORE_STOPPED = "stopped"
internal const val CORE_READY = "ready"
internal const val PROFILE_REFRESH_INTERVAL_MS = 2_000L
private const val SESSION_TIMEOUT_MS = 6_000L
