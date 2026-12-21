package app.tekit.primary.apps

import android.content.Context
import android.provider.Settings
import app.tekit.protocol.Endpoints

/**
 * Primary writes the device install allowlist for the Managed Profile installation it owns.
 * Main User installations remain with Daemon because Companion has no profile-owner or MDM write
 * authority there.
 */
internal object InstallAllowlist {
    private val lock = Any()

    /**
     * Ensures [packageName] is listed in `Settings.Global.install_whitelist`. The value is a
     * semicolon-wrapped list; an already listed package needs no write. Any write is read back
     * before the installation may be dispatched.
     */
    fun ensure(context: Context, packageName: String) {
        val entry = packageName.trim()
        require(entry.isNotEmpty()) { "the install allowlist package name is blank" }
        synchronized(lock) {
            val resolver = context.contentResolver
            val current = Settings.Global.getString(resolver, Endpoints.INSTALL_WHITELIST_KEY)
            val next = allowlistWithPackage(current, entry) ?: return
            Settings.Global.putString(resolver, Endpoints.INSTALL_WHITELIST_KEY, next)
            val stored = Settings.Global.getString(resolver, Endpoints.INSTALL_WHITELIST_KEY)
            check(entry in allowlistEntries(stored)) {
                "the install allowlist entry for $entry did not read back"
            }
        }
    }
}

/** The stored `;a;b;` value with [packageName] appended, or null when it is already present. */
internal fun allowlistWithPackage(current: String?, packageName: String): String? {
    val entry = packageName.trim()
    if (entry.isEmpty()) return null
    val entries = allowlistEntries(current)
    if (entry in entries) return null
    return (entries + entry).joinToString(";", prefix = ";", postfix = ";")
}

internal fun allowlistEntries(value: String?): List<String> =
    value.orEmpty().split(';').map(String::trim).filter(String::isNotEmpty)
