package app.tekit.vpn

/**
 * The VPN proxies the two MDM apps and nothing else. The App itself is not in this list, so its
 * traffic bypasses the tunnel; VpnService.Builder cannot mix allowed and disallowed apps.
 */
internal fun vpnAllowedPackages(): List<String> = listOf(MDM_STORE_PACKAGE, MDM_SERVICE_PACKAGE)

internal const val MDM_STORE_PACKAGE = "com.iflytek.mdmstore"
internal const val MDM_SERVICE_PACKAGE = "com.iflytek.mdmservice"
