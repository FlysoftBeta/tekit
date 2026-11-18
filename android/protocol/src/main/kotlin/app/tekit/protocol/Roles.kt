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

@Serializable
enum class WorkMode {
    @SerialName("adb") ADB,
    @SerialName("root") ROOT,
}

enum class Membership {
    /** Must be online for the system to work at all. */
    REQUIRED,

    /** Started by someone else; discovered and used when present. */
    OPTIONAL,

    /** Started by its superior when an operation needs it. */
    ON_DEMAND,

    /** Not part of this mode; operations needing it fail with UNSUPPORTED_MODE. */
    UNAVAILABLE,
}

object Modes {
    fun forUid(uid: Int): WorkMode? =
        when (uid) {
            ROOT_UID -> WorkMode.ROOT
            SHELL_UID -> WorkMode.ADB
            else -> null
        }

    fun membership(mode: WorkMode, role: Role): Membership =
        when (role) {
            Role.ENG -> Membership.REQUIRED
            Role.ADB -> Membership.OPTIONAL
            Role.CMDSRV,
            Role.CMDSRV_PRIV ->
                when (mode) {
                    WorkMode.ADB -> Membership.UNAVAILABLE
                    WorkMode.ROOT -> Membership.ON_DEMAND
                }
        }

    const val ROOT_UID = 0
    const val SHELL_UID = 2000
}
