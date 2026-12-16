package app.tekit.daemon

import android.os.Bundle
import app.tekit.daemon.system.ProviderClient
import app.tekit.protocol.Endpoints

/** The protocol, source and target of one connection owner query. */
internal data class CompanionOwnerQuery(
    val protocol: Int,
    val sourceIp: String,
    val sourcePort: Int,
    val targetIp: String,
    val targetPort: Int,
) {
    /** The bridge extras of this query, keyed by their wire names. */
    fun extras(): Map<String, Any> = linkedMapOf(
        Endpoints.BRIDGE_EXTRA_OWNER_PROTOCOL to protocol,
        Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_IP to sourceIp,
        Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_PORT to sourcePort,
        Endpoints.BRIDGE_EXTRA_OWNER_TARGET_IP to targetIp,
        Endpoints.BRIDGE_EXTRA_OWNER_TARGET_PORT to targetPort,
    )
}

/**
 * Builds one owner query from the typed method's fields. A blank address or a port outside
 * 0..65535 has no query.
 */
internal fun companionOwnerQuery(
    protocol: Int,
    sourceIp: String?,
    sourcePort: Int,
    targetIp: String?,
    targetPort: Int,
): CompanionOwnerQuery? {
    if (sourceIp.isNullOrBlank() || targetIp.isNullOrBlank()) return null
    if (sourcePort !in 0..65535 || targetPort !in 0..65535) return null
    return CompanionOwnerQuery(protocol, sourceIp, sourcePort, targetIp, targetPort)
}

/**
 * Resolves the owner of one connection through the main-user companion App's bridge provider.
 *
 * Each lookup opens [Endpoints.BRIDGE_AUTHORITY] in [Endpoints.USER_ID] and calls
 * [Endpoints.BRIDGE_METHOD_RESOLVE_OWNER] with the query's extras. The provider's owner string is
 * returned when non-blank; a missing reply, a missing owner, a provider failure and an exception
 * all answer null. The lookup holds no shared lock.
 */
internal class CompanionOwnerLookup(
    private val fetch: (CompanionOwnerQuery) -> String?,
    private val onFailure: (Throwable) -> Unit = {},
) {
    fun lookup(query: CompanionOwnerQuery): String? = try {
        fetch(query)?.takeIf { it.isNotBlank() }
    } catch (failure: Exception) {
        onFailure(failure)
        null
    } catch (failure: LinkageError) {
        onFailure(failure)
        null
    }

    companion object {
        /** A lookup over [providers] through the main-user bridge provider. */
        fun over(
            providers: ProviderClient,
            onFailure: (Throwable) -> Unit = {},
        ): CompanionOwnerLookup = CompanionOwnerLookup(
            fetch = { query -> resolveThroughMainUserBridge(providers, query) },
            onFailure = onFailure,
        )
    }
}

private fun resolveThroughMainUserBridge(
    providers: ProviderClient,
    query: CompanionOwnerQuery,
): String? {
    val extras = Bundle().apply {
        query.extras().forEach { (key, value) ->
            when (value) {
                is Int -> putInt(key, value)
                is String -> putString(key, value)
                else -> throw IllegalStateException(
                    "the owner extra $key has type ${value::class.java.name}",
                )
            }
        }
    }
    val reply = providers.withProvider(Endpoints.BRIDGE_AUTHORITY, Endpoints.USER_ID) { provider ->
        providers.call(
            provider,
            Endpoints.BRIDGE_AUTHORITY,
            Endpoints.BRIDGE_METHOD_RESOLVE_OWNER,
            null,
            extras,
        )
    }
    return reply?.getString(Endpoints.BRIDGE_REPLY_OWNER)
}
