package app.tekit.daemon.core

import android.os.Bundle
import app.tekit.daemon.core.ProviderClient.USER_ID

/**
 * Settings.Secure / Settings.Global through the settings provider. The daemon has no
 * ContentResolver, so every access goes through ProviderClient.
 */
internal object SettingsStore {
    private const val AUTHORITY = "settings"
    private const val GET_SECURE = "GET_secure"
    private const val PUT_SECURE = "PUT_secure"
    private const val GET_GLOBAL = "GET_global"
    private const val PUT_GLOBAL = "PUT_global"
    private const val VALUE = "value"

    fun secure(key: String): String? = read(GET_SECURE, key)

    fun putSecure(key: String, value: String?) = write(PUT_SECURE, key, value)

    fun global(key: String): String? = read(GET_GLOBAL, key)

    fun putGlobal(key: String, value: String?) = write(PUT_GLOBAL, key, value)

    private fun read(method: String, key: String): String? = ProviderClient.withProvider(AUTHORITY) { provider ->
        ProviderClient.call(provider, AUTHORITY, method, key, arguments())
            ?.getString(VALUE)
    }

    private fun write(method: String, key: String, value: String?) {
        ProviderClient.withProvider(AUTHORITY) { provider ->
            ProviderClient.call(provider, AUTHORITY, method, key, arguments().apply {
                putString(VALUE, value)
            })
        }
    }

    private fun arguments(): Bundle = Bundle().apply { putInt("_user", USER_ID) }

    @Synchronized
    fun ensureInstallWhitelisted(packageName: String) {
        val current = global(INSTALL_WHITELIST).orEmpty()
        val updated = ListCodec.addDelimited(current, packageName, ';', wrapped = true) ?: return
        putGlobal(INSTALL_WHITELIST, updated)
    }

    @Synchronized
    fun removeInstallWhitelisted(packages: Collection<String>) {
        val current = global(INSTALL_WHITELIST) ?: return
        val updated = ListCodec.removeDelimited(current, packages, ';', wrapped = true) ?: return
        putGlobal(INSTALL_WHITELIST, updated)
    }

    @Synchronized
    fun ensurePersistentApps(packages: Collection<String>) {
        val current = global(PERSISTENT_APPS)
        val updated = ListCodec.merge(current, packages, ',') ?: return
        putGlobal(PERSISTENT_APPS, updated)
    }

    @Synchronized
    fun removePersistentApps(packages: Collection<String>) {
        val current = global(PERSISTENT_APPS) ?: return
        val updated = ListCodec.removeDelimited(current, packages, ',', wrapped = false) ?: return
        putGlobal(PERSISTENT_APPS, updated)
    }

    @Synchronized
    fun ensureSecureComponent(key: String, component: String) {
        val current = secure(key)
        val updated = ListCodec.addDelimited(current, component, ':', wrapped = false) ?: return
        putSecure(key, updated)
    }

    @Synchronized
    fun removeSecureComponent(key: String, component: String) {
        val current = secure(key) ?: return
        val updated = ListCodec.removeDelimited(current, listOf(component), ':', wrapped = false) ?: return
        putSecure(key, updated)
    }

    @Synchronized
    fun ensureSecureCommaValue(key: String, value: String, defaults: String? = null) {
        val current = secure(key) ?: defaults
        val updated = ListCodec.addDelimited(current, value, ',', wrapped = false) ?: return
        putSecure(key, updated)
    }

    @Synchronized
    fun removeSecureCommaValue(key: String, value: String) {
        val current = secure(key) ?: return
        val updated = ListCodec.removeDelimited(current, listOf(value), ',', wrapped = false) ?: return
        putSecure(key, updated)
    }

    const val INSTALL_WHITELIST = "install_whitelist"
    const val PERSISTENT_APPS = "persistent_app_white_list"
    const val ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
    const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
    const val ICON_BLACKLIST = "icon_blacklist"
    const val ALWAYS_ON_VPN_APP = "always_on_vpn_app"
    const val ALWAYS_ON_VPN_LOCKDOWN = "always_on_vpn_lockdown"
    const val ASSISTANT = "assistant"
    const val ADB_ENABLED = "adb_enabled"
}
