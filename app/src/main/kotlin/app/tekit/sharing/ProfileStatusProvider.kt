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
import android.os.IBinder
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.CrossProfileVpnSession

/** Reads fresh preferences through Companion's live connection. Call from a worker thread. */
internal fun readSharedPrimaryPreferences(context: Context): SharedPrimaryPreferences? =
    CompanionStatusSharing(context).readLivePreferences()

class ProfileStatusProvider : ContentProvider() {
    private val sharing by lazy { PrimaryStatusSharing(checkNotNull(context)) }
    private var bridge: PrimaryBridge? = null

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
        val (preferences, primary) = withLocalStatusIdentity {
            sharing.readForCaller(uri, caller, uid, pid, allowPending = true) { preferences, _ ->
                preferences to primaryBridge(uri, caller, uid)
            }
        }
        cancellationSignal?.throwIfCanceled()
        return MatrixCursor(STATUS_COLUMNS, 1).apply {
            if (preferences != null) addRow(arrayOf(
                if (preferences.autoActivation) 1 else 0,
                if (preferences.vpnWanted) 1 else 0,
            ))
            setExtras(Bundle().apply { putBinder(STATUS_READER, primary) })
        }
    }

    // Called under PrimaryStatusSharing's grant lock after rechecking the query URI.
    private fun primaryBridge(uri: Uri, caller: String?, uid: Int): PrimaryBridge =
        bridge?.takeIf { it.uri == uri && it.authorizedUid == uid }
            ?: PrimaryBridge(uri, caller, uid).also { bridge = it }

    private inner class PrimaryBridge(val uri: Uri, val caller: String?, val authorizedUid: Int) : IPrimaryBridge.Stub() {
        override fun readPreferences(): LongArray {
            val uid = requireCaller()
            val pid = Binder.getCallingPid()
            return withLocalStatusIdentity {
                sharing.readForCaller(uri, caller, uid, pid, allowPending = false) { preferences, _ ->
                    preferences?.encodeStatusValues() ?: longArrayOf()
                }
            }
        }

        override fun sync(nonce: String?, companion: IBinder?): Bundle? {
            val uid = requireCaller()
            val pid = Binder.getCallingPid()
            val (preferences, connectionId) = withLocalStatusIdentity {
                sharing.readForCaller(uri, caller, uid, pid, allowPending = false) { preferences, token ->
                    preferences to token
                }
            }
            if (preferences == null || nonce == null || companion == null) return null
            val coreTun = CrossProfileVpnSession.coreTunStatus(connectionId, nonce, companion) ?: return null
            return Bundle().apply {
                putLongArray(SYNC_PREFERENCES, preferences.encodeStatusValues())
                putString(SYNC_CORE_TUN, coreTun)
            }
        }

        private fun requireCaller(): Int = Binder.getCallingUid().also {
            if (it != authorizedUid) throw SecurityException("Status sharing grant required")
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

internal inline fun <T> withLocalStatusIdentity(action: () -> T): T {
    val identity = Binder.clearCallingIdentity()
    return try {
        action()
    } finally {
        Binder.restoreCallingIdentity(identity)
    }
}
