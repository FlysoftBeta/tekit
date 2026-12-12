package app.tekit.daemon

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.daemon.install.Installer
import app.tekit.daemon.mdm.MdmStore
import app.tekit.daemon.mdm.SelfRegistration
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The daemon's binder surface. It only accepts calls from the installed companion App's uid; the
 * App receives this binder through its exported bridge provider.
 */
internal class DaemonServer(
    private val context: Context,
    private val appUid: Int,
) {
    @Volatile
    private var packageManager: android.content.pm.IPackageManager? = null

    @Volatile
    private var packageInstaller: android.content.pm.IPackageInstaller? = null

    @Volatile
    private var self: MdmStore.Row? = null

    @Volatile
    private var lastError: String? = null

    val binder: IBinder = object : IDaemonService.Stub() {
        override fun call(method: String?, paramsJson: String?): String {
            checkCaller()
            return dispatch(method.orEmpty(), paramsJson.orEmpty())
        }

        override fun callAsync(method: String?, paramsJson: String?, callback: IDaemonCallback?) {
            checkCaller()
            Thread({
                val frame = dispatch(method.orEmpty(), paramsJson.orEmpty())
                runCatching { callback?.onFrame(frame) }
            }, "daemon-rpc").start()
        }
    }

    fun onBridge(
        packageManager: android.content.pm.IPackageManager,
        packageInstaller: android.content.pm.IPackageInstaller,
    ) {
        this.packageManager = packageManager
        this.packageInstaller = packageInstaller
        Thread({
            try {
                self = SelfRegistration.ensure(context)
                lastError = null
            } catch (failure: Throwable) {
                lastError = failure.message ?: failure.javaClass.simpleName
                Log.e(TAG, "self registration failed", failure)
            }
        }, "daemon-self").start()
    }

    private fun checkCaller() {
        val caller = Binder.getCallingUid()
        if (appUid >= 0 && caller != appUid) {
            throw SecurityException("only the companion App may call the daemon (caller $caller, app $appUid)")
        }
    }

    private fun dispatch(method: String, paramsJson: String): String = try {
        val result = when (method) {
            "ping" -> JSONObject().put("ok", true)
            "status" -> status()
            "self.ensure" -> selfEnsure()
            "self.install" -> selfInstall(JSONObject(paramsJson.ifBlank { "{}" }))
            else -> failureFrame("UNKNOWN_METHOD", "unknown method: $method")
        }
        if (result.has("ok") && result.optBoolean("ok") == false) {
            result.toString()
        } else {
            JSONObject().put("ok", true).put("result", result).toString()
        }
    } catch (error: Throwable) {
        Log.e(TAG, "RPC $method failed", error)
        failureFrame("INTERNAL", error.message ?: error.javaClass.simpleName).toString()
    }

    private fun status(): JSONObject = JSONObject().apply {
        put("uid", Process.myUid())
        put("appUid", appUid)
        put("packageManager", packageManager != null)
        put("packageInstaller", packageInstaller != null)
        put("self", self?.toJson())
        put("lastError", lastError)
    }

    private fun selfEnsure(): JSONObject {
        val row = SelfRegistration.ensure(context)
        self = row
        lastError = null
        return row.toJson()
    }

    private fun selfInstall(params: JSONObject): JSONObject {
        val installer = Installer(
            packageManager ?: throw IllegalStateException("PackageManager binder is not attached"),
            packageInstaller ?: throw IllegalStateException("PackageInstaller binder is not attached"),
        )
        val paths = when {
            params.has("paths") -> {
                val array: JSONArray = params.getJSONArray("paths")
                (0 until array.length()).map { File(array.getString(it)) }
            }
            params.has("path") -> listOf(File(params.getString("path")))
            else -> throw IllegalArgumentException("self.install needs path or paths")
        }
        val packageName = params.optString("packageName", SelfRegistration.APP_PACKAGE)
        val versionCode = params.optInt("versionCode", 0)
        if (packageName == SelfRegistration.APP_PACKAGE) {
            val prepared = SelfRegistration.ensureForApk(context, paths.first())
            installer.install(paths, packageName, versionCode, params.optLong("timeoutMs", 10 * 60_000L))
            self = SelfRegistration.ensure(context)
            return prepared.toJson().put("installedVersionCode", self?.versionCode ?: versionCode)
        }
        installer.install(paths, packageName, versionCode, params.optLong("timeoutMs", 10 * 60_000L))
        return JSONObject().put("packageName", packageName).put("versionCode", versionCode)
    }

    private fun MdmStore.Row.toJson(): JSONObject = JSONObject().apply {
        put("appId", appId)
        put("name", name)
        put("packageName", packageName)
        put("downloadUrl", downloadUrl)
        put("size", size)
        put("versionCode", versionCode)
        put("versionName", versionName)
        put("signature", signature)
        put("md5", md5)
    }

    private fun failureFrame(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("code", code).put("message", message)

    private companion object {
        const val TAG = "tekit-daemon"
    }
}
