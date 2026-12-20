package app.tekit.sharing

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import app.tekit.DockActivity
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.primary.PrimaryRuntime
import app.tekit.state.DockOpenMode
import app.tekit.state.SharedPrimaryPreferences

class ProfileStatusProvider : ContentProvider() {
    private var bridge: PrimaryBridge? = null

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        queryArgs: Bundle?,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        val app = context?.applicationContext as? TekitApplication
        if (app == null || app.role != RuntimeRole.PRIMARY) {
            throw SecurityException("Status sharing grant required")
        }
        val runtime = app.primaryRuntime
        require(projection == null && (queryArgs == null || queryArgs.isEmpty))
        cancellationSignal?.throwIfCanceled()
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        val caller = callingPackage
        val primary = withLocalStatusIdentity {
            runtime.statusSharing.readForCaller(uri, caller, uid, pid, allowPending = true) { preferences, _ ->
                if (preferences == null) null else primaryBridge(runtime, uri, caller, uid)
            }
        }
        cancellationSignal?.throwIfCanceled()
        return MatrixCursor(emptyArray(), 0).apply {
            if (primary != null) setExtras(Bundle().apply { putBinder(STATUS_READER, primary) })
        }
    }

    // Called under PrimaryStatusSharing's grant lock after rechecking the query URI.
    private fun primaryBridge(runtime: PrimaryRuntime, uri: Uri, caller: String?, uid: Int): PrimaryBridge =
        bridge?.takeIf { it.uri == uri && it.authorizedUid == uid }
            ?: PrimaryBridge(runtime, uri, caller, uid).also { bridge = it }

    private inner class PrimaryBridge(
        private val runtime: PrimaryRuntime,
        val uri: Uri,
        private val caller: String?,
        val authorizedUid: Int,
    ) : IPrimaryBridge.Stub() {
        override fun readPreferences(nonce: String?): LongArray {
            if (!hasLiveCompanion(nonce)) return longArrayOf()
            return readAuthorized { preferences, _ ->
                preferences?.encodeStatusValues() ?: longArrayOf()
            }
        }

        private fun hasLiveCompanion(nonce: String?): Boolean {
            val connectionId = authorizedConnectionId() ?: return false
            return nonce != null && runtime.profileConnection.hasActiveCompanion(connectionId, nonce)
        }

        private fun authorizedConnectionId(): String? = readAuthorized { preferences, token ->
            token.takeIf { preferences != null }
        }

        private fun <T> readAuthorized(result: (SharedPrimaryPreferences?, String) -> T): T {
            val uid = requireCaller()
            val pid = Binder.getCallingPid()
            return withLocalStatusIdentity {
                runtime.statusSharing.readForCaller(uri, caller, uid, pid, allowPending = false, result = result)
            }
        }

        override fun sync(nonce: String?, companion: ICompanionEndpoint?, accessibilityConnected: Boolean): Bundle? {
            val connectionId = authorizedConnectionId() ?: return null
            if (nonce == null || companion == null) return null
            val coreTun = runtime.profileConnection.syncCompanion(connectionId, nonce, companion, accessibilityConnected)
                ?: return null
            val preferences = withLocalStatusIdentity { runtime.statusSharing.readSyncPreferences(uri) } ?: return null
            return Bundle().apply {
                putLongArray(SYNC_PREFERENCES, preferences.encodeStatusValues())
                putString(SYNC_CORE_TUN, coreTun)
            }
        }

        override fun openDock(nonce: String?): Boolean {
            if (!hasLiveCompanion(nonce)) return false
            return withLocalStatusIdentity {
                statusOperation(false) {
                    val primary = checkNotNull(context)
                    val state = runtime.state
                    if (!state.companionInstalled || state.dockOpenMode != DockOpenMode.HOME) {
                        return@statusOperation false
                    }
                    val intent = Intent(primary, DockActivity::class.java)
                        .setAction(Intent.ACTION_ASSIST)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    primary.startActivity(intent)
                    true
                }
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
