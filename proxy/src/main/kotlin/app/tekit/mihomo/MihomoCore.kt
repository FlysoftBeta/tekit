package app.tekit.mihomo

import android.util.Log
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What tekit forces onto the user's profile before mihomo sees it. The native side owns the merge
 * rules (see docs/architecture.md, "mihomo 配置合成").
 */
@Serializable
data class CoreOverrides(
    /** Detached VpnService TUN fd; ownership passes to mihomo. */
    val tunFd: Int,
    val rewriterPort: Int,
    /** Rule payloads without the target, e.g. `DOMAIN-SUFFIX,example.com`. */
    val rewriterRules: List<String>,
    /** `127.0.0.1:<port>` for the external controller (metacubexd talks to it). */
    val controller: String,
    val secret: String,
    /** Directory with the metacubexd static files, served at `/ui`. */
    val uiDir: String,
    /** False forces `find-process-mode: off`; true keeps the profile's mode for PROCESS-NAME rules. */
    val findProcess: Boolean,
    /** Detached fd of the Companion main user TUN; mihomo owns it. Absent starts no second TUN inbound. */
    val forwardTunFd: Int? = null,
)

class MihomoException(message: String) : Exception(message)

/** Names the app that owns a connection, for mihomo's PROCESS-NAME rules. */
fun interface ConnectionOwnerResolver {
    /**
     * Called on a kernel thread while the connection waits for its rule match, so it must not
     * block for long. [protocol] is `IPPROTO_TCP` or `IPPROTO_UDP`; null when the owner is unknown.
     */
    fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String?

    /**
     * Resolves a connection that arrived through a TUN listener. [inboundName] is mihomo's inbound
     * name, `DEFAULT-TUN` for the top-level TUN or `companion-tun` for the second TUN. Resolvers
     * that do not distinguish inbounds use the default delegation.
     */
    fun resolve(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
        inboundName: String?,
    ): String? = resolve(protocol, source, target)
}

/** In-process mihomo (Clash Meta) kernel, built from Go into libmihomo.so. One instance per process. */
object MihomoCore {
    @Volatile
    var ownerResolver: ConnectionOwnerResolver? = null

    init {
        System.loadLibrary("mihomo")
        check(nativeInit()) { "mihomo could not register the connection owner callback" }
    }

    private const val TAG = "tekit-mihomo"

    external fun version(): String

    /** Null when [profileYaml] parses as a mihomo config, else mihomo's error text. */
    fun validate(homeDir: String, profileYaml: String): String? = nativeValidate(homeDir, profileYaml)

    /** Starts (or restarts with) the merged config. Throws [MihomoException] with mihomo's error. */
    fun start(homeDir: String, profileYaml: String, overrides: CoreOverrides) {
        val error = nativeStart(homeDir, profileYaml, Json.encodeToString(CoreOverrides.serializer(), overrides))
        if (error != null) throw MihomoException(error)
    }

    /** Stops the kernel and closes the TUN descriptors it owns. Idempotent. */
    external fun stop()

    /** Called from native code; see `owner.go`. */
    @JvmStatic
    private fun resolvePackage(
        protocol: Int,
        sourceIp: String,
        sourcePort: Int,
        targetIp: String,
        targetPort: Int,
        inboundName: String?,
    ): String? {
        val resolver = ownerResolver ?: return null
        return try {
            resolver.resolve(
                protocol,
                InetSocketAddress(InetAddress.getByName(sourceIp), sourcePort),
                InetSocketAddress(InetAddress.getByName(targetIp), targetPort),
                inboundName,
            )
        } catch (failure: Exception) {
            Log.w(TAG, "Could not resolve the owner of $sourceIp:$sourcePort", failure)
            null
        }
    }

    private external fun nativeInit(): Boolean

    private external fun nativeValidate(homeDir: String, profileYaml: String): String?

    private external fun nativeStart(homeDir: String, profileYaml: String, overridesJson: String): String?
}
