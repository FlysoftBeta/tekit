package app.tekit

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import app.tekit.bridge.ISystemdService
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Uids

/**
 * teksystemd reverse-connects through this provider and hands over its binder. Only root, system
 * and shell may attach; the App never binds the daemon.
 */
class BridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        require(method == Endpoints.BRIDGE_METHOD_ATTACH) { "Unsupported bridge method: $method" }
        val callerUid = Binder.getCallingUid()
        if (callerUid != Uids.ROOT && callerUid != Uids.SYSTEM && callerUid != Uids.SHELL) {
            throw SecurityException("Bridge attach requires root, system or shell")
        }
        val binder = requireNotNull(extras?.getBinder(Endpoints.BRIDGE_EXTRA_BINDER)) {
            "Missing systemd binder"
        }
        SystemdConnection.attach(ISystemdService.Stub.asInterface(binder))
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = throw UnsupportedOperationException()

    override fun getType(uri: Uri): String = throw UnsupportedOperationException()

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()
}
