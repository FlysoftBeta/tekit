package app.tekit.daemon.core

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.UserManager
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

    /** Grants one app op through the hidden `AppOpsManager.setMode` overloads. */
    fun allowAppOps(packageName: String, uid: Int, operation: String) {
        val manager = appOpsManager()
        try {
            val stringVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(String::class.java, Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType),
                    )
            }
            if (stringVariant != null) {
                stringVariant.invoke(manager, operation, uid, packageName, AppOpsManager.MODE_ALLOWED)
                return
            }
            val op = AppOpsManager::class.java.getMethod("strOpToOp", String::class.java).invoke(null, operation) as Int
            val intVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType),
                    )
            } ?: throw RpcException(ErrorCode.INTERNAL, "AppOpsManager.setMode is unavailable")
            intVariant.invoke(manager, op, uid, packageName, AppOpsManager.MODE_ALLOWED)
        } catch (failure: InvocationTargetException) {
            throw reflectFailure("could not allow app op $operation", failure.targetException)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not allow app op $operation", failure)
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(ErrorCode.INTERNAL, "could not allow app op $operation: ${failure.describe()}", failure)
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

    fun isUserUnlocked(): Boolean {
        val manager = context.getSystemService(UserManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "user service is unavailable")
        return manager.isUserUnlocked
    }

    fun startApp() {
        val component = mainActivity()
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
