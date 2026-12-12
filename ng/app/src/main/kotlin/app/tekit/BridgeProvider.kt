package app.tekit

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.Log
import app.tekit.bridge.IDaemonService

/**
 * Exported so the daemon (uid 1000) can attach. Only the system uid is accepted; the daemon gets its
 * binder to the App here, and the App returns the PackageManager/PackageInstaller binders the daemon
 * cannot reach itself.
 */
class BridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != "attach") throw IllegalArgumentException("unsupported bridge method: $method")
        if (Binder.getCallingUid() != Process.SYSTEM_UID) {
            throw SecurityException("attach requires uid ${Process.SYSTEM_UID}")
        }
        val binder = extras?.getBinder("daemon")
            ?: throw IllegalArgumentException("missing daemon binder")
        DaemonRegistry.attach(IDaemonService.Stub.asInterface(binder))

        val reply = Bundle()
        val packageManager = systemPackageManager()
        pipeBinder(packageManager, reply, "packageManager")
        runCatching {
            val installer = packageManager?.javaClass?.getMethod("getPackageInstaller")?.invoke(packageManager)
            pipeBinder(installer, reply, "packageInstaller")
        }.onFailure { Log.w(TAG, "could not read PackageInstaller binder", it) }
        Log.i(TAG, "daemon attached; binders=${reply.keySet()}")
        return reply
    }

    private fun systemPackageManager(): Any? = runCatching {
        Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null)
    }.onFailure { Log.w(TAG, "could not get the package manager", it) }.getOrNull()

    private fun pipeBinder(value: Any?, bundle: Bundle, key: String) {
        if (value == null) return
        val binder = runCatching {
            value.javaClass.getMethod("asBinder").invoke(value) as? IBinder
        }.getOrNull() ?: return
        bundle.putBinder(key, binder)
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = throw UnsupportedOperationException()

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = throw UnsupportedOperationException()

    private companion object {
        const val TAG = "tekit-app-bridge"
    }
}
