package app.tekit.mihomo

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
    val mitmProxyPort: Int,
    /** Rule payloads without the target, e.g. `DOMAIN-SUFFIX,example.com`. */
    val mitmRules: List<String>,
    /** `127.0.0.1:<port>` for the external controller (metacubexd talks to it). */
    val controller: String,
    val secret: String,
    /** Directory with the metacubexd static files, served at `/ui`. */
    val uiDir: String,
)

class MihomoException(message: String) : Exception(message)

/** In-process mihomo (Clash Meta) kernel, built from Go into libmihomo.so. One instance per process. */
object MihomoCore {
    init {
        System.loadLibrary("mihomo")
    }

    external fun version(): String

    /** Null when [profileYaml] parses as a mihomo config, else mihomo's error text. */
    fun validate(homeDir: String, profileYaml: String): String? = nativeValidate(homeDir, profileYaml)

    /** Starts (or restarts with) the merged config. Throws [MihomoException] with mihomo's error. */
    fun start(homeDir: String, profileYaml: String, overrides: CoreOverrides) {
        val error = nativeStart(homeDir, profileYaml, Json.encodeToString(CoreOverrides.serializer(), overrides))
        if (error != null) throw MihomoException(error)
    }

    /** Stops the kernel and closes the TUN fd it owns. Idempotent. */
    external fun stop()

    private external fun nativeValidate(homeDir: String, profileYaml: String): String?

    private external fun nativeStart(homeDir: String, profileYaml: String, overridesJson: String): String?
}
