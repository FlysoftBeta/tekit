package app.tekit.daemon.common

/**
 * The two OEM MDM applications tekit maintains. eng orchestrates one cmdsrvpriv per target
 * because a setuid process can only reach the database of its own package.
 */
internal object MdmTargets {
    const val STORE = "com.iflytek.mdmstore"
    const val SERVICE = "com.iflytek.mdmservice"

    val all = listOf(STORE, SERVICE)
}
