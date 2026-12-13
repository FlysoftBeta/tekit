package app.tekit.vpn

import app.tekit.rewriter.LocalPolicy
import app.tekit.rewriter.RewriterPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One immutable snapshot of the App state the VPN needs. The App owns and publishes it; the VPN
 * never reads App files or its own copy of that state.
 *
 * [hiddenPackages] are extra packages to hide besides the managed ones, [managedApps] and
 * [pendingInstalls]. The local-admin window belongs to [LocalAdminController], which the VPN
 * service adds to the policy it builds, so it is not part of this snapshot.
 */
data class VpnConfig(
    val findProcess: Boolean = false,
    val blockTelemetry: Boolean = false,
    val useLocalPolicy: Boolean = false,
    val localPolicy: LocalPolicy = LocalPolicy(),
    val hiddenPackages: List<String> = emptyList(),
    val managedApps: List<String> = emptyList(),
    val pendingInstalls: Set<String> = emptySet(),
) {
    /** The built-in rules always hide tekit itself; this adds every package the App manages. */
    internal fun toPolicy(): RewriterPolicy = RewriterPolicy(
        blockTelemetry = blockTelemetry,
        useLocalPolicy = useLocalPolicy,
        localPolicy = localPolicy,
        hiddenPackages = (hiddenPackages + managedApps + pendingInstalls)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct(),
    )
}

/**
 * The App's published [VpnConfig]. The rewriter reads the current value per request, so a settings
 * change needs no restart.
 */
object VpnStateSource {
    private val mutableConfig = MutableStateFlow<VpnConfig?>(null)
    val config: StateFlow<VpnConfig?> = mutableConfig.asStateFlow()

    /** Publishes a new snapshot; null means the App has no configuration to offer yet. */
    fun publish(config: VpnConfig?) {
        mutableConfig.value = config
    }

    internal fun current(): VpnConfig? = mutableConfig.value
}
