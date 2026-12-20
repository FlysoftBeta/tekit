package app.tekit.vpn

import android.os.IBinder

/** Access to the App's confirmed common profile connection. */
interface ProfileBridge {
    /** Returns the active connection ID using local checks, without calling the peer. */
    fun connectionId(): String?

    /** Opens a transport for the active Primary Binder in Companion. */
    fun primary(): PrimaryConnection?
}

interface PrimaryConnection {
    /** The same Primary Binder that serves the bridge's other operations. */
    val binder: IBinder

    fun sync(nonce: String, companion: IBinder): PrimaryStatus?

    /** Releases this transport's local state and discards any pending result without calling Primary. */
    fun close()
}

data class PrimaryStatus(val coreTun: String, val vpnWanted: Boolean)
