package app.tekit.daemon.core

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.RemoteException
import android.os.ServiceManager
import android.os.UserManager
import app.tekit.daemon.core.device.SettingsSecure
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit

/**
 * A system Context built inside app_process. It is what lets teksystemd send broadcasts, parse
 * APKs, start the App and set app ops even though no package context exists; secure settings go
 * through [SettingsSecure]. Only teksystemd may use it; the process must have a prepared main Looper.
 */
internal class SystemContext private constructor(val context: Context) {
    fun appOpsMode(packageName: String, uid: Int, operation: String): Int {
        val manager = appOpsManager()
        return try {
            manager.checkOpNoThrow(operation, uid, packageName)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not read app op $operation", failure)
        }
    }

    /** Sets one app op mode through the hidden `AppOpsManager.setMode` overloads. */
    fun setAppOpsMode(packageName: String, uid: Int, operation: String, mode: Int) {
        val manager = appOpsManager()
        try {
            val stringVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(String::class.java, Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType),
                    )
            }
            if (stringVariant != null) {
                stringVariant.invoke(manager, operation, uid, packageName, mode)
                return
            }
            val op = AppOpsManager::class.java.getMethod("strOpToOp", String::class.java).invoke(null, operation) as Int
            val intVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType),
                    )
            } ?: throw RpcException(ErrorCode.INTERNAL, "AppOpsManager.setMode is unavailable")
            intVariant.invoke(manager, op, uid, packageName, mode)
        } catch (failure: InvocationTargetException) {
            throw reflectFailure("could not set app op $operation to $mode", failure.targetException)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not set app op $operation to $mode", failure)
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(ErrorCode.INTERNAL, "could not set app op $operation to $mode: ${failure.describe()}", failure)
        }
    }

    fun secureString(key: String): String? = SettingsSecure.get(key)

    fun putSecureString(key: String, value: String) {
        SettingsSecure.put(key, value)
    }

    fun clearSecureString(key: String) {
        SettingsSecure.clear(key)
    }

    /** Serializes the read-modify-write of the whitelist; concurrent installs would drop entries. */
    private val whitelistLock = Any()

    /**
     * Adds [packageName] to the OEM silent-install whitelist (`Settings.Global`) when it is not
     * already listed, keeping the `;a;b;` shape. Idempotent; the entry is left in place.
     */
    fun ensureInstallWhitelisted(packageName: String) = synchronized(whitelistLock) {
        val current = SettingsSecure.getGlobal(Endpoints.INSTALL_WHITELIST_KEY).orEmpty()
        val packages = current.split(';').filter { it.isNotEmpty() }
        if (packages.contains(packageName)) {
            return@synchronized
        }
        val updated = (packages + packageName).joinToString(separator = ";", prefix = ";", postfix = ";")
        SettingsSecure.putGlobal(Endpoints.INSTALL_WHITELIST_KEY, updated)
    }

    /** Drops [packages] from the OEM silent-install whitelist; packages it does not list are ignored. */
    fun removeInstallWhitelisted(packages: Collection<String>) = synchronized(whitelistLock) {
        val current = SettingsSecure.getGlobal(Endpoints.INSTALL_WHITELIST_KEY) ?: return@synchronized
        val listed = current.split(';').filter { it.isNotEmpty() }
        val remaining = listed.filter { it !in packages }
        if (remaining.size == listed.size) return@synchronized
        val updated = if (remaining.isEmpty()) "" else remaining.joinToString(separator = ";", prefix = ";", postfix = ";")
        SettingsSecure.putGlobal(Endpoints.INSTALL_WHITELIST_KEY, updated)
    }

    /** Serializes the read-modify-write of the persistent-app list. */
    private val persistentAppsLock = Any()

    /** Adds the missing [packages] to the OEM persistent-app list; others stay. The list is comma-separated. */
    fun ensurePersistentApps(packages: Collection<String>) = synchronized(persistentAppsLock) {
        val current = SettingsSecure.getGlobal(Endpoints.SETTING_PERSISTENT_APP_WHITE_LIST)
        val merged = mergePersistentApps(current, packages) ?: return@synchronized
        SettingsSecure.putGlobal(Endpoints.SETTING_PERSISTENT_APP_WHITE_LIST, merged)
    }

    /** Drops [packages] from the persistent-app list; packages it does not list are ignored. */
    fun removePersistentApps(packages: Collection<String>) = synchronized(persistentAppsLock) {
        val current = SettingsSecure.getGlobal(Endpoints.SETTING_PERSISTENT_APP_WHITE_LIST) ?: return@synchronized
        val remaining = withoutPersistentApps(current, packages) ?: return@synchronized
        SettingsSecure.putGlobal(Endpoints.SETTING_PERSISTENT_APP_WHITE_LIST, remaining)
    }

    /** The enabled state of [packageName] (`PackageManager.COMPONENT_ENABLED_STATE_*`); NOT_FOUND when it is absent. */
    fun applicationEnabledSetting(packageName: String): Int =
        packageCall("read the enabled state of $packageName") {
            it.getApplicationEnabledSetting(packageName, Endpoints.USER_ID)
        }

    /** Enables [packageName] (true) or returns it to its manifest default (null). */
    fun setApplicationEnabled(packageName: String, enabled: Boolean?) {
        val state = if (enabled == true) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        packageCall("set the enabled state of $packageName") {
            it.setApplicationEnabledSetting(packageName, state, 0, Endpoints.USER_ID, CALLING_PACKAGE)
        }
    }

    /** The enabled state of [component] (`PackageManager.COMPONENT_ENABLED_STATE_*`); NOT_FOUND when it is absent. */
    fun componentEnabledSetting(component: String): Int =
        packageCall("read the enabled state of $component") {
            it.getComponentEnabledSetting(componentName(component), Endpoints.USER_ID)
        }

    /** Sets [component] to [state]; NOT_FOUND when it is absent. */
    fun setComponentEnabled(component: String, state: Int) {
        val name = componentName(component)
        packageCall("set the enabled state of $component") {
            // The calling-package argument was added to this binder call in API 34.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                it.setComponentEnabledSetting(name, state, 0, Endpoints.USER_ID, CALLING_PACKAGE)
            } else {
                it.setComponentEnabledSetting(name, state, 0, Endpoints.USER_ID)
            }
        }
    }

    private fun componentName(component: String): ComponentName =
        ComponentName.unflattenFromString(component)
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "not a component name: $component")

    private fun <T> packageCall(what: String, call: (IPackageManager) -> T): T {
        val manager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw RpcException(ErrorCode.INTERNAL, "package manager is unavailable")
        return try {
            call(manager)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.NOT_FOUND, "could not $what: ${failure.describe()}", failure)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not $what: ${failure.describe()}", failure)
        } catch (failure: RemoteException) {
            throw RpcException(ErrorCode.UNAVAILABLE, "could not $what: ${failure.describe()}", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}", failure)
        }
    }

    fun isUserUnlocked(): Boolean {
        val manager = context.getSystemService(UserManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "user service is unavailable")
        return manager.isUserUnlocked
    }

    fun startApp() = startActivity(mainActivity())

    fun startActivity(component: String) {
        val parsed = ComponentName.unflattenFromString(component)
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "not a component name: $component")
        startActivity(parsed)
    }

    private fun startActivity(component: ComponentName) {
        val command = listOf(
            "/system/bin/am",
            "start",
            "-W",
            "-n",
            component.flattenToString(),
            "--user",
            Endpoints.USER_ID.toString(),
        )
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not run am: ${failure.describe()}", failure)
        }
        val finished = try {
            process.waitFor(30, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            process.destroy()
            throw RpcException(ErrorCode.TIMEOUT, "am did not start ${component.flattenToString()} within 30s")
        }
        val output = try {
            process.inputStream.bufferedReader().use { it.readText() }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not read am output: ${failure.describe()}", failure)
        }
        if (process.exitValue() != 0) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not start ${component.flattenToString()}: ${output.trim()}",
            )
        }
    }

    fun reboot() {
        val power = context.getSystemService(PowerManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "power service is unavailable")
        try {
            power.reboot(null)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not reboot the device", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not reboot the device", failure)
        }
    }

    fun sendRefreshDataBroadcast() {
        val intent = Intent(Endpoints.ACTION_REFRESH_SERVICE_DATA)
            .setComponent(refreshReceiver())
            .putExtra("isOnlyWhiteList", true)
            .putExtra("syncApplist", 1)
            .putExtra("serviceSyncWhiteUrl", true)
        try {
            context.sendBroadcast(intent)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not send the MDM refresh broadcast", failure)
        }
    }

    fun sendBroadcast(intent: Intent) {
        try {
            context.sendBroadcast(intent)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not send broadcast ${intent.action}", failure)
        }
    }

    private fun appOpsManager(): AppOpsManager = context.getSystemService(AppOpsManager::class.java)
        ?: throw RpcException(ErrorCode.INTERNAL, "app ops service is unavailable")

    private fun mainActivity(): ComponentName =
        ComponentName(Endpoints.APP_PACKAGE, "${Endpoints.APP_PACKAGE}.MainActivity")

    private fun refreshReceiver(): ComponentName {
        val parts = Endpoints.MDM_REFRESH_RECEIVER.split('/')
        return ComponentName(parts[0], parts[1])
    }

    private fun reflectFailure(message: String, cause: Throwable): RpcException = when (cause) {
        is SecurityException -> RpcException(ErrorCode.PERMISSION_DENIED, message, cause)
        else -> RpcException(ErrorCode.INTERNAL, "$message: ${cause.describe()}", cause)
    }

    companion object {
        private const val CALLING_PACKAGE = "android"

        /** The list with [wanted] added, or null when it already holds all of them. */
        internal fun mergePersistentApps(current: String?, wanted: Collection<String>): String? {
            val listed = persistentApps(current)
            val missing = wanted.filter { it !in listed }.distinct()
            if (missing.isEmpty()) return null
            return (listed + missing).joinToString(",")
        }

        /** The list without [removed], or null when it lists none of them. */
        internal fun withoutPersistentApps(current: String, removed: Collection<String>): String? {
            val listed = persistentApps(current)
            val remaining = listed.filter { it !in removed }
            if (remaining.size == listed.size) return null
            return remaining.joinToString(",")
        }

        private fun persistentApps(value: String?): List<String> =
            value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        fun create(): SystemContext = try {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getMethod("systemMain").invoke(null)
            val context = threadClass.getMethod("getSystemContext").invoke(thread) as Context
            SystemContext(context)
        } catch (failure: InvocationTargetException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not create a system Context: ${failure.targetException.describe()}",
                failure.targetException,
            )
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not create a system Context: ${failure.describe()}",
                failure,
            )
        } catch (failure: LinkageError) {
            throw RpcException(ErrorCode.INTERNAL, "could not create a system Context: ${failure.describe()}", failure)
        }
    }
}
