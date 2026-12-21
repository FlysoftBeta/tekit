package app.tekit.primary.bootstrap

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import app.tekit.BuildConfig
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints

/** Exposes the Primary startup outcome and daemon session readiness to the bootstrap shell. */
class PrimaryStartupProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != Endpoints.SHELL_UID) {
            val message = if (method == Endpoints.PRIMARY_DAEMON_SESSION_METHOD) {
                "Primary daemon readiness requires the shell UID"
            } else {
                "Primary startup receipts require the shell UID"
            }
            throw SecurityException(message)
        }
        if (method != Endpoints.PRIMARY_STARTUP_METHOD && method != Endpoints.PRIMARY_DAEMON_SESSION_METHOD) {
            throw UnsupportedOperationException()
        }

        val identity = Binder.clearCallingIdentity()
        return try {
            val localContext = requireNotNull(context)
            if (!ManagementAuthority(localContext).primaryAllowed()) return null
            val request = arg ?: return null
            if (method == Endpoints.PRIMARY_STARTUP_METHOD) {
                readStartupReceipt(request)
            } else {
                readDaemonSession(localContext.applicationContext as? TekitApplication, request)
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun readStartupReceipt(request: String): Bundle? {
        val outcome = PrimaryStartupReceipt.read(
            request,
            currentUserId(),
            BuildConfig.PRODUCT_VERSION,
            SystemClock.elapsedRealtime(),
        )
        val resultKey = when (outcome) {
            PrimaryStartupReceipt.Outcome.READY -> Endpoints.PRIMARY_STARTUP_RECEIPT
            PrimaryStartupReceipt.Outcome.PREPARATION_FAILED -> Endpoints.PRIMARY_STARTUP_PREPARATION_FAILED
            null -> return null
        }
        return Bundle().apply { putString(resultKey, request) }
    }

    private fun readDaemonSession(app: TekitApplication?, productVersion: String): Bundle? {
        if (productVersion != BuildConfig.PRODUCT_VERSION || app == null || app.role != RuntimeRole.PRIMARY) return null
        if (!app.primaryRuntime.daemonReady) return null
        return Bundle().apply { putInt(Endpoints.PRIMARY_DAEMON_READY_USER, currentUserId()) }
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
