package app.tekit.daemon.system

import android.os.Bundle
import android.os.SystemClock
import app.tekit.protocol.Endpoints

/**
 * `Settings.Secure` / `Settings.Global` through the settings provider's external provider handle.
 *
 * Every read-modify-write helper runs under one lock, because concurrent ensure/install passes must
 * not overwrite each other's list value. A helper returns the value it wrote, or `null` when the
 * stored value already had the requested shape and no write was needed.
 */
internal class SettingsStore(private val providers: ProviderClient) {
    private val lock = Any()

    fun secure(key: String): String? = read(SECURE_GET, key)

    fun putSecure(key: String, value: String?) {
        synchronized(lock) { write(SECURE_PUT, key, value) }
    }

    fun clearSecureIfMatching(key: String, expected: String) {
        synchronized(lock) {
            if (secure(key) == expected) write(SECURE_PUT, key, null)
        }
    }

    fun global(key: String): String? = read(GLOBAL_GET, key)

    fun putGlobal(key: String, value: String?) {
        write(GLOBAL_PUT, key, value)
    }

    fun addAccessibilityComponent(component: String): String? = synchronized(lock) {
        val updated = ListCodec.add(secure(ACCESSIBILITY_SERVICES), component, COLON) ?: return@synchronized null
        putSecure(ACCESSIBILITY_SERVICES, updated)
        putSecure(ACCESSIBILITY_ENABLED, "1")
        updated
    }

    fun removeAccessibilityComponent(component: String): String? = synchronized(lock) {
        val updated = ListCodec.remove(secure(ACCESSIBILITY_SERVICES), listOf(component), COLON)
            ?: return@synchronized null
        putSecure(ACCESSIBILITY_SERVICES, updated)
        if (ListCodec.values(updated, COLON).isEmpty()) {
            putSecure(ACCESSIBILITY_ENABLED, "0")
        }
        updated
    }

    /**
     * Adds an icon to hide. The system default is `rotate,headset`; an unset setting means that
     * default, and writing the setting replaces it, so the first write starts from the default.
     */
    fun addIconBlacklist(entry: String): String? = synchronized(lock) {
        val current = secure(ICON_BLACKLIST) ?: DEFAULT_ICON_BLACKLIST
        val updated = ListCodec.add(current, entry, COMMA) ?: return@synchronized null
        putSecure(ICON_BLACKLIST, updated)
        updated
    }

    fun removeIconBlacklist(entry: String): String? = synchronized(lock) {
        val current = secure(ICON_BLACKLIST) ?: DEFAULT_ICON_BLACKLIST
        val updated = ListCodec.remove(current, listOf(entry), COMMA) ?: return@synchronized null
        putSecure(ICON_BLACKLIST, updated)
        updated
    }

    fun mergePersistentApps(apps: Collection<String>): String? = synchronized(lock) {
        val updated = ListCodec.merge(global(PERSISTENT_APPS), apps, COMMA) ?: return@synchronized null
        putGlobal(PERSISTENT_APPS, updated)
        updated
    }

    fun removePersistentApps(apps: Collection<String>): String? = synchronized(lock) {
        val updated = ListCodec.remove(global(PERSISTENT_APPS), apps, COMMA) ?: return@synchronized null
        putGlobal(PERSISTENT_APPS, updated)
        updated
    }

    fun addInstallWhitelist(packages: Collection<String>): String? = synchronized(lock) {
        val updated = ListCodec.merge(global(INSTALL_WHITELIST), packages, SEMICOLON, wrapped = true)
            ?: return@synchronized null
        putGlobal(INSTALL_WHITELIST, updated)
        updated
    }

    fun addInstallWhitelist(packageName: String): String? = addInstallWhitelist(listOf(packageName))

    fun removeInstallWhitelist(packages: Collection<String>): String? = synchronized(lock) {
        val updated = ListCodec.remove(global(INSTALL_WHITELIST), packages, SEMICOLON, wrapped = true)
            ?: return@synchronized null
        putGlobal(INSTALL_WHITELIST, updated)
        updated
    }

    fun removeInstallWhitelist(packageName: String): String? = removeInstallWhitelist(listOf(packageName))

    /**
     * Writes `adb_enabled` and reads it back for up to two seconds. The MDM recomputes the policy
     * asynchronously, so the settings provider can reject the new value for a short moment. A
     * value that still does not read back is left for the next ensure pass rather than retried
     * forever here.
     */
    fun setAdbEnabled(enabled: Boolean) {
        synchronized(lock) {
            val value = if (enabled) "1" else "0"
            if (global(ADB_ENABLED) == value) {
                return
            }
            val deadline = SystemClock.uptimeMillis() + ADB_READ_BACK_TIMEOUT_MS
            while (true) {
                putGlobal(ADB_ENABLED, value)
                if (global(ADB_ENABLED) == value) {
                    return
                }
                if (SystemClock.uptimeMillis() >= deadline) {
                    return
                }
                SystemClock.sleep(ADB_READ_BACK_POLL_MS)
            }
        }
    }

    private fun read(method: String, key: String): String? = providers.withProvider(AUTHORITY) { provider ->
        providers.call(provider, AUTHORITY, method, key, userArguments())?.getString(VALUE)
    }

    private fun write(method: String, key: String, value: String?) {
        providers.withProvider(AUTHORITY) { provider ->
            providers.call(
                provider,
                AUTHORITY,
                method,
                key,
                userArguments().apply { putString(VALUE, value) },
            )
        }
    }

    private fun userArguments(): Bundle = Bundle().apply { putInt(USER_KEY, Endpoints.USER_ID) }

    private companion object {
        const val AUTHORITY = "settings"
        const val SECURE_GET = "GET_secure"
        const val SECURE_PUT = "PUT_secure"
        const val GLOBAL_GET = "GET_global"
        const val GLOBAL_PUT = "PUT_global"
        const val USER_KEY = "_user"
        const val VALUE = "value"
        const val ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
        const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
        const val ICON_BLACKLIST = "icon_blacklist"
        const val PERSISTENT_APPS = "persistent_app_white_list"
        const val INSTALL_WHITELIST = "install_whitelist"
        const val ADB_ENABLED = "adb_enabled"
        const val DEFAULT_ICON_BLACKLIST = "rotate,headset"
        const val COLON = ':'
        const val COMMA = ','
        const val SEMICOLON = ';'
        const val ADB_READ_BACK_TIMEOUT_MS = 2_000L
        const val ADB_READ_BACK_POLL_MS = 200L
    }
}
