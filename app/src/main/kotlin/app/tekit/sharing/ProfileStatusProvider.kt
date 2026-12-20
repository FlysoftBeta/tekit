package app.tekit.sharing

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Process
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints
import app.tekit.state.SharedPrimaryPreferences

private const val READ_SHARED_PRIMARY_PREFERENCES = "readSharedPrimaryPreferences"
private const val SHARED_PRIMARY_PREFERENCES = "preferences"

/** Reads through the local status sharing process. Call from a worker thread. */
internal fun readSharedPrimaryPreferences(context: Context): SharedPrimaryPreferences? = statusOperation(null) {
    if (currentUserId() != Endpoints.USER_ID) return@statusOperation null
    val uri = Uri.Builder().scheme("content").authority(profileStatusAuthority(context.packageName)).build()
    context.contentResolver.call(uri, READ_SHARED_PRIMARY_PREFERENCES, null, null)
        ?.getLongArray(SHARED_PRIMARY_PREFERENCES)?.let(::decodeStatusValues)
}

class ProfileStatusProvider : ContentProvider() {
    private val sharing by lazy { PrimaryStatusSharing(checkNotNull(context)) }
    private val companionSharing by lazy { CompanionStatusSharing(checkNotNull(context)) }
    private val companionReader = CompanionStatusReader()

    override fun onCreate(): Boolean = true

    override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle? {
        val providerContext = context ?: return null
        if (authority != profileStatusAuthority(providerContext.packageName)) return null
        return call(method, arg, extras)
    }

    // Android 9 selects this Provider by its sole authority before dispatching call.
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = statusOperation(null) {
        if (method != READ_SHARED_PRIMARY_PREFERENCES || arg != null || extras != null ||
            !matchesLocalCompanionStatusCaller(Process.myUid(), Binder.getCallingUid()) ||
            callingPackage != checkNotNull(context).packageName
        ) return@statusOperation null

        val identity = Binder.clearCallingIdentity()
        try {
            val preferences = (companionSharing.view(companionReader) as? CompanionStatusView.Ready)?.preferences
                ?: return@statusOperation null
            Bundle().apply { putLongArray(SHARED_PRIMARY_PREFERENCES, preferences.encodeStatusValues()) }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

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
                return readForCaller(uri, caller, uid, pid)?.encodeStatusValues() ?: longArrayOf()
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
