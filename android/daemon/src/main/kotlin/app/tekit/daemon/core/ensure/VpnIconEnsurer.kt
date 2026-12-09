package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy

/** Keeps the status-bar VPN icon hidden through SystemUI's `icon_blacklist`. */
internal class VpnIconEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "vpn-icon"

    override suspend fun apply(desired: DevicePolicy) {
        hideVpnIcon(system.secureString(SETTING))?.let { system.putSecureString(SETTING, it) }
    }

    override suspend fun restore(desired: DevicePolicy) {
        showVpnIcon(system.secureString(SETTING))?.let { system.putSecureString(SETTING, it) }
    }

    internal companion object {
        private const val SETTING = "icon_blacklist"
        private const val VPN_ICON_SLOT = "vpn"

        /** SystemUI's blacklist when the setting is unset; writing the setting replaces it. */
        private const val DEFAULT_ICON_BLACKLIST = "rotate,headset"

        /** The blacklist with the VPN slot added, or null when it is already hidden. */
        fun hideVpnIcon(current: String?): String? {
            val entries = (current ?: DEFAULT_ICON_BLACKLIST)
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (VPN_ICON_SLOT in entries) return null
            return (entries + VPN_ICON_SLOT).joinToString(",")
        }

        /** The blacklist without the VPN slot, or null when it is not hidden. */
        fun showVpnIcon(current: String?): String? {
            val entries = current?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return null
            if (VPN_ICON_SLOT !in entries) return null
            return (entries - VPN_ICON_SLOT).joinToString(",")
        }
    }
}
