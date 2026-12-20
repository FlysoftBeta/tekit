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
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints

/** Exposes the matching Primary startup outcome to the bootstrap shell. */
class PrimaryStartupProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != Endpoints.SHELL_UID) {
            throw SecurityException("Primary startup receipts require the shell UID")
        }
        if (method != Endpoints.PRIMARY_STARTUP_METHOD) throw UnsupportedOperationException()

        val identity = Binder.clearCallingIdentity()
        return try {
            if (!ManagementAuthority(requireNotNull(context)).primaryAllowed()) return null
            val request = arg ?: return null
            val outcome = PrimaryStartupReceipt.read(
                request,
                currentUserId(),
                BuildConfig.VERSION_CODE,
                SystemClock.elapsedRealtime(),
            )
            val resultKey = when (outcome) {
                PrimaryStartupReceipt.Outcome.READY -> Endpoints.PRIMARY_STARTUP_RECEIPT
                PrimaryStartupReceipt.Outcome.PREPARATION_FAILED -> Endpoints.PRIMARY_STARTUP_PREPARATION_FAILED
                null -> return null
            }
            Bundle().apply { putString(resultKey, request) }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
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
