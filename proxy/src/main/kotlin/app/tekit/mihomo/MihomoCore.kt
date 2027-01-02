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
)

class MihomoException(message: String) : Exception(message)

/** Names the app that owns a connection, for mihomo's PROCESS-NAME rules. */
fun interface ConnectionOwnerResolver {
    /**
     * Called on a kernel thread while the connection waits for its rule match, so it must not
     * block for long. [protocol] is `IPPROTO_TCP` or `IPPROTO_UDP`; null when the owner is unknown.
     */
    fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String?
}

fun interface TailscaleLoginListener {
    /** Called on a kernel thread. A null URL clears the request for this outbound instance. */
    fun onLoginChanged(id: Long, name: String, url: String?)
}

/** In-process mihomo (Clash Meta) kernel, built from Go into libmihomo.so. One instance per process. */
object MihomoCore {
    @Volatile
    var ownerResolver: ConnectionOwnerResolver? = null

    @Volatile
    var tailscaleLoginListener: TailscaleLoginListener? = null

    init {
        System.loadLibrary("mihomo")
        check(nativeInit()) { "mihomo could not register its native callbacks" }
    }

    @JvmStatic
    private fun onTailscaleLoginChanged(id: Long, name: String, url: String?) {
        tailscaleLoginListener?.onLoginChanged(id, name, url)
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

    /** Whether the running listener still holds this TUN descriptor. */
    external fun hasActiveTun(fd: Int): Boolean

    /** Stops the kernel and closes the TUN fd it owns. Idempotent. */
    external fun stop()

    /** Called from native code; see `owner.go`. */
    @JvmStatic
    private fun resolvePackage(
        protocol: Int,
        sourceIp: String,
        sourcePort: Int,
        targetIp: String,
        targetPort: Int,
    ): String? {
        val resolver = ownerResolver ?: return null
        return try {
            resolver.resolve(
                protocol,
                InetSocketAddress(InetAddress.getByName(sourceIp), sourcePort),
                InetSocketAddress(InetAddress.getByName(targetIp), targetPort),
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
