package app.tekit.daemon.eng

import android.app.IActivityManager
import android.app.IUidObserver
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.bridge.IEngListener
import app.tekit.bridge.IEngService
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Events
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.Uids
import app.tekit.protocol.RpcError
import app.tekit.protocol.TopologySnapshot
import app.tekit.protocol.WireJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AppLink(
    private val scope: CoroutineScope,
    private val supervisor: Supervisor,
    private val handlers: Handlers,
) {
    private val callingPackage = if (DaemonEnv.uid == Uids.ROOT) "root" else "com.android.shell"
    private val engBinder = EngBinder()
    private val attachMutex = Mutex()

    @Volatile
    private var appUid: Int? = null

    private val listenerLock = Any()
    private var currentListener: ListenerRegistration? = null

    fun start() {
        scope.launch {
            supervisor.snapshotChanges.collect { snapshot ->
                synchronized(listenerLock) { currentListener?.send(snapshot) }
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                activityManager().registerUidObserver(
                    uidObserver, UID_OBSERVER_ACTIVE or UID_OBSERVER_GONE, PROCESS_STATE_UNKNOWN, callingPackage,
                )
            } catch (e: Exception) {
                Log.e(engLogTag, "Could not register App UID observer", e)
            }
            // The App may be installed and started after eng, so attachment is also a discovery
            // loop. The UID observer makes reattachment immediate; this loop covers cold starts.
            while (true) {
                attachMutex.withLock {
                    val hasLiveListener = synchronized(listenerLock) {
                        currentListener?.binder?.isBinderAlive == true
                    }
                    if (!hasLiveListener) tryAttachQuietly()
                }
                delay(1_000)
            }
        }
    }

    private val uidObserver = object : IUidObserver.Stub() {
        override fun onUidActive(uid: Int) {
            // During bootstrap the App is installed after eng started, so the UID may only become
            // resolvable now.
            val expected = appUid ?: resolveAppUid() ?: return
            if (uid != expected) return
            scope.launch(Dispatchers.IO) {
                attachMutex.withLock {
                    val hasLiveListener = synchronized(listenerLock) { currentListener?.binder?.isBinderAlive == true }
                    if (!hasLiveListener) tryAttach()
                }
            }
        }

        override fun onUidGone(uid: Int, disabled: Boolean) = Unit
        override fun onUidIdle(uid: Int, disabled: Boolean) = Unit
        override fun onUidStateChanged(uid: Int, procState: Int, procStateSeq: Long, capability: Int) = Unit

        override fun onUidStateChanged(uid: Int, procState: Int, procStateSeq: Long) = Unit
        override fun onUidCachedChanged(uid: Int, cached: Boolean) = Unit
        override fun onUidProcAdjChanged(uid: Int) = Unit
        override fun onUidProcAdjChanged(uid: Int, adj: Int) = Unit
    }

    private fun activityManager(): IActivityManager = checkNotNull(
        IActivityManager.Stub.asInterface(ServiceManager.getService("activity")),
    ) { "Activity manager is unavailable" }

    private fun tryAttach() {
        try {
            attach()
        } catch (e: Exception) {
            Log.w(engLogTag, "Could not attach to the App", e)
        }
    }

    private fun tryAttachQuietly() {
        try {
            attach()
        } catch (e: Exception) {
            // Expected while the App is not installed yet or is still starting.
            Log.d(engLogTag, "App is not attachable yet: ${e.message}")
        }
    }

    private fun resolveAppUid(): Int? = try {
        Framework.packageUid(Endpoints.APP_PACKAGE, USER_ID)
    } catch (failure: app.tekit.protocol.RpcException) {
        null
    }

    private fun attach() {
        val activityManager = activityManager()
        val authority = Endpoints.BRIDGE_AUTHORITY
        val token = Binder()
        val holder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            activityManager.getContentProviderExternal(authority, USER_ID, token, "tekit-eng")
        } else {
            activityManager.getContentProviderExternal(authority, USER_ID, token)
        }
        checkNotNull(holder) {
            "App bridge provider is unavailable"
        }
        try {
            // The provider registers its listener inside the attach call, so the App UID must be
            // known before calling it.
            appUid = checkNotNull(holder.info) { "App bridge holder has no provider info" }.applicationInfo.uid
            val provider = checkNotNull(holder.provider) { "App bridge holder has no provider" }
            val extras = Bundle().apply { putBinder(Endpoints.BRIDGE_EXTRA_BINDER, engBinder) }
            ProviderCall.attach(provider, callingPackage, authority, extras)
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activityManager.removeContentProviderExternalAsUser(authority, token, USER_ID)
            } else {
                activityManager.removeContentProviderExternal(authority, token)
            }
        }
    }

    private inner class EngBinder : IEngService.Stub() {
        override fun call(method: String?, paramsJson: String?): String {
            if (Binder.getCallingUid() != appUid) {
                return failure(ErrorCode.PERMISSION_DENIED, "Only the App can call eng")
            }
            if (method == null || paramsJson == null) {
                return failure(ErrorCode.BAD_REQUEST, "Method and params JSON are required")
            }
            val params = try {
                WireJson.json.parseToJsonElement(paramsJson)
            } catch (e: IllegalArgumentException) {
                return failure(ErrorCode.BAD_REQUEST, "Invalid params JSON: ${e.message}")
            }
            return FrameCodec.encode(runBlocking { handlers.dispatch(0, method, params) })
        }

        override fun setListener(listener: IEngListener?) {
            if (Binder.getCallingUid() != appUid) throw SecurityException("Only the App can set the eng listener")
            val registration = ListenerRegistration(requireNotNull(listener))
            synchronized(listenerLock) {
                currentListener?.drop()
                try {
                    registration.binder.linkToDeath(registration, 0)
                } catch (e: RemoteException) {
                    Log.d(engLogTag, "App listener died before registration", e)
                    return
                }
                currentListener = registration
                registration.send(supervisor.snapshot.value)
            }
        }
    }

    private inner class ListenerRegistration(private val listener: IEngListener) : IBinder.DeathRecipient {
        val binder: IBinder = listener.asBinder()
        private var lastRevision = -1L

        override fun binderDied() = synchronized(listenerLock) { drop() }

        fun send(snapshot: TopologySnapshot) {
            if (snapshot.revision <= lastRevision) return
            val event = Events.TopologyChanged
            val json = WireJson.json.encodeToString(event.payload, snapshot)
            try {
                listener.onEvent(event.name, json)
                lastRevision = snapshot.revision
            } catch (_: RemoteException) {
                drop()
            }
        }

        fun drop() {
            if (currentListener !== this) return
            currentListener = null
            binder.unlinkToDeath(this, 0)
        }
    }

    private fun failure(code: ErrorCode, message: String) = FrameCodec.encode(Frame.Failure(0, RpcError(code, message)))

    private companion object {
        const val USER_ID = 0
        const val UID_OBSERVER_GONE = 1 shl 1
        const val UID_OBSERVER_ACTIVE = 1 shl 3
        const val PROCESS_STATE_UNKNOWN = -1
    }
}
