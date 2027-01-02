package app.tekit.daemon.system

import android.os.Bundle
import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `Settings.Secure` / `Settings.Global` through the settings provider's external provider handle.
 *
 * Every read-modify-write helper runs under one lock, because concurrent ensure/install passes must
 * not overwrite each other's list value. A helper returns the value it wrote, or `null` when the
 * stored value already had the requested shape and no write was needed.
 */
internal class SettingsStore(private val providers: ProviderClient) {
    private val lock = Any()
    private val persistentUpdates = mutableMapOf<String, Boolean>()
    private val pendingPersistentRestores = mutableSetOf<String>()

    fun secure(key: String): String? = read(SECURE_GET, key)

    fun putSecure(key: String, value: String?) {
        write(SECURE_PUT, key, value)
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
    fun addIconBlacklist(entry: String): String? = updateIconBlacklist {
        ListCodec.add(it, entry, COMMA)
    }

    fun removeIconBlacklist(entry: String): String? = updateIconBlacklist {
        ListCodec.remove(it, listOf(entry), COMMA)
    }

    private fun mergePersistentApps(apps: Collection<String>): String? = updateGlobalList(PERSISTENT_APPS) {
        ListCodec.merge(it, apps - persistentUpdates.keys, COMMA)
    }

    /** Explicit policy removal also cancels restoration from an earlier install. */
    fun forgetPersistentApps(apps: Collection<String>) = synchronized(lock) {
        removePersistentApps(apps)
        cancelPersistentRestores(apps.toSet())
    }

    /** Serializes a policy pass with the short list changes at either end of an APK replacement. */
    fun reconcilePersistentApps(
        scope: Set<String>,
        desired: Set<String>,
        canAdd: (String) -> Boolean,
    ) = synchronized(lock) {
        val disabled = scope - desired
        cancelPersistentRestores(disabled)
        pendingPersistentRestores.toList().forEach(::restorePersistentEntry)
        val current = global(PERSISTENT_APPS)
        val next = reconcilePersistentAppList(current, disabled, desired, persistentUpdates.keys, canAdd)
        if (next != null) putGlobal(PERSISTENT_APPS, next)
    }

    private fun cancelPersistentRestores(apps: Set<String>) {
        pendingPersistentRestores.removeAll(apps)
        apps.forEach { if (it in persistentUpdates) persistentUpdates[it] = false }
    }

    class PersistentAppSuspension(val wasListed: Boolean, private val finish: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) finish()
        }
    }

    fun suspendPersistentApp(packageName: String): PersistentAppSuspension = synchronized(lock) {
        if (packageName in persistentUpdates) {
            throw RpcException(ErrorCode.UNAVAILABLE, "$packageName already has an active install")
        }
        val listed = isPersistentAppListed(packageName)
        persistentUpdates[packageName] = packageName in pendingPersistentRestores || listed
        try {
            removePersistentApps(listOf(packageName))
        } catch (failure: Throwable) {
            try {
                finishPersistentUpdate(packageName)
            } catch (restoreFailure: Exception) {
                failure.addSuppressed(restoreFailure)
            }
            throw failure
        }
        PersistentAppSuspension(listed) { finishPersistentUpdate(packageName) }
    }

    fun isPersistentAppListed(packageName: String): Boolean =
        packageName in ListCodec.values(global(PERSISTENT_APPS), COMMA)

    fun confirmPersistentAppUnlisted(packageName: String, allowReload: Boolean) {
        if (allowReload) SystemClock.sleep(PERSISTENT_LIST_GRACE_MS)
        if (isPersistentAppListed(packageName)) {
            throw RpcException(ErrorCode.UNAVAILABLE, "$packageName is still on the persistent-app list")
        }
    }

    private fun removePersistentApps(apps: Collection<String>) = updateGlobalList(PERSISTENT_APPS) {
        ListCodec.remove(it, apps, COMMA)
    }

    private fun finishPersistentUpdate(packageName: String) = synchronized(lock) {
        if (persistentUpdates.remove(packageName) != true) return@synchronized
        pendingPersistentRestores += packageName
        restorePersistentEntry(packageName)
    }

    private fun restorePersistentEntry(packageName: String) {
        if (packageName in persistentUpdates) return
        mergePersistentApps(listOf(packageName))
        if (isPersistentAppListed(packageName)) pendingPersistentRestores -= packageName
    }

    fun addInstallWhitelist(packages: Collection<String>): String? = updateGlobalList(INSTALL_WHITELIST) {
        ListCodec.merge(it, packages, SEMICOLON, wrapped = true)
    }

    fun removeInstallWhitelist(packages: Collection<String>): String? = updateGlobalList(INSTALL_WHITELIST) {
        ListCodec.remove(it, packages, SEMICOLON, wrapped = true)
    }

    private inline fun updateIconBlacklist(update: (String) -> String?): String? = synchronized(lock) {
        val current = secure(ICON_BLACKLIST) ?: DEFAULT_ICON_BLACKLIST
        val updated = update(current) ?: return@synchronized null
        putSecure(ICON_BLACKLIST, updated)
        updated
    }

    private inline fun updateGlobalList(key: String, update: (String?) -> String?): String? = synchronized(lock) {
        val updated = update(global(key)) ?: return@synchronized null
        putGlobal(key, updated)
        updated
    }

    /**
     * Writes `adb_enabled` and reads it back for up to two seconds. The MDM recomputes the policy
     * asynchronously, so the settings provider can reject the new value for a short moment.
     * Returns whether the observed setting matches the requested value.
     */
    fun setAdbEnabled(enabled: Boolean): Boolean = synchronized(lock) {
        val value = if (enabled) "1" else "0"
        var observed = global(ADB_ENABLED)
        val deadline = SystemClock.uptimeMillis() + ADB_READ_BACK_TIMEOUT_MS
        while (observed != value) {
            putGlobal(ADB_ENABLED, value)
            observed = global(ADB_ENABLED)
            if (observed == value || SystemClock.uptimeMillis() >= deadline) break
            SystemClock.sleep(ADB_READ_BACK_POLL_MS)
        }
        observed == value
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
        const val PERSISTENT_LIST_GRACE_MS = 1_000L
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
