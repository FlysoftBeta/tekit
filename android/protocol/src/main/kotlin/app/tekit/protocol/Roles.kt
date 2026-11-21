package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Role {
    @SerialName("adb") ADB,
    @SerialName("eng") ENG,
    @SerialName("cmdsrv") CMDSRV,
    @SerialName("cmdsrvpriv") CMDSRV_PRIV,
}

/** UIDs the fixed mechanism distinguishes. Everything else is decided by the kernel. */
object Uids {
    const val ROOT = 0
    const val SYSTEM = 1000
    const val SHELL = 2000
}
