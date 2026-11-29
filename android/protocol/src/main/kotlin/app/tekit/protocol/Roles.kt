package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Every process role in the deployment. `tek*d` names are split by privilege level; the
 * responsibilities of teksystemd are separate entrypoints (tekboot / tekdaemon).
 */
@Serializable
enum class Role {
    @SerialName("systemd") SYSTEMD,
    @SerialName("adbd") ADBD,
    @SerialName("rootd") ROOTD,
    @SerialName("filed") FILED,
    @SerialName("mdmstore") MDMSTORE,
    @SerialName("mdmservice") MDMSERVICE,
    @SerialName("launcher") LAUNCHER,
    ;

    val processName: String
        get() = "tek" + name.lowercase()
}

/** UIDs the fixed mechanism distinguishes. Everything else is decided by the kernel. */
object Uids {
    const val ROOT = 0
    const val SYSTEM = 1000
    const val SHELL = 2000
}
