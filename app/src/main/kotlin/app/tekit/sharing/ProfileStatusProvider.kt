package app.tekit.sharing

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import app.tekit.state.SharedPrimaryPreferences

class ProfileStatusProvider : ContentProvider() {
    private val sharing by lazy { PrimaryStatusSharing(checkNotNull(context)) }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        queryArgs: Bundle?,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        require(projection == null && (queryArgs == null || queryArgs.isEmpty))
        cancellationSignal?.throwIfCanceled()
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        val caller = callingPackage
        val preferences = readForCaller(uri, caller, uid, pid)
        cancellationSignal?.throwIfCanceled()
        return MatrixCursor(STATUS_COLUMNS, 1).apply {
            if (preferences != null) addRow(arrayOf(
                if (preferences.autoActivation) 1 else 0,
                if (preferences.vpnWanted) 1 else 0,
            ))
            setExtras(Bundle().apply { putBinder(STATUS_READER, statusReader(uri, caller, uid)) })
        }
    }

    private fun statusReader(uri: Uri, caller: String?, authorizedUid: Int): IPrimaryStatusReader.Stub =
        object : IPrimaryStatusReader.Stub() {
            override fun readPreferences(): LongArray {
                val uid = Binder.getCallingUid()
                if (uid != authorizedUid) throw SecurityException("Status sharing grant required")
                val pid = Binder.getCallingPid()
                val preferences = readForCaller(uri, caller, uid, pid) ?: return longArrayOf()
                return longArrayOf(
                    if (preferences.autoActivation) 1L else 0L,
                    if (preferences.vpnWanted) 1L else 0L,
                )
            }
        }

    private fun readForCaller(uri: Uri, caller: String?, uid: Int, pid: Int): SharedPrimaryPreferences? {
        val identity = Binder.clearCallingIdentity()
        return try {
            sharing.queryFrom(uri, caller, uid, pid)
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
    ): Cursor {
        require(selection == null && selectionArgs == null && sortOrder == null)
        return query(uri, projection, null, null)
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
