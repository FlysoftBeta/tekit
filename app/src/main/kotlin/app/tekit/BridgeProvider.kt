package app.tekit

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.AppRole
import app.tekit.protocol.Endpoints
import app.tekit.protocol.hasSystemAppId
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * The App's exported bridge: tekit-daemon attaches here and receives everything it needs to operate.
 *
 * Only callers with the system app ID may call `attach`. The reply carries the package service
 * binders and the current App APK metadata. The daemon validates the bridge contract's keys.
 * Package facts come from the public [PackageManager], and reflection provides the two hidden
 * package binders.
 */
class BridgeProvider : ContentProvider() {
    /** One APK digest per process: the APK is over 100 MB with GeckoView, so hashing per attach stalls. */
    private val digestLock = Any()
    private var cachedDigest: ApkDigest? = null

    private data class ApkDigest(
        val sourceDir: String,
        val size: Long,
        val md5: String,
    )

    /**
     * The APK this process was started from. The OEM may replace the package without ending the
     * process, and the framework then updates `applicationInfo` in place, so the path is kept here.
     */
    private var processSourceDir = ""

    override fun onCreate(): Boolean {
        processSourceDir = context?.applicationInfo?.sourceDir.orEmpty()
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val role = context?.let(AppIdentity::role)
        if (method == Endpoints.BRIDGE_METHOD_ACTION_KEY_DEHYDRATE ||
            method == Endpoints.BRIDGE_METHOD_ACTION_KEY_TEARDOWN
        ) {
            if (role != AppRole.MAIN) throw SecurityException("Action Key requires the Main role")
            val daemon = requireActionKeyDaemon(extras)
            val app = context?.applicationContext as? TekitApplication
                ?: throw IllegalStateException("the App runtime is unavailable")
            if (method == Endpoints.BRIDGE_METHOD_ACTION_KEY_DEHYDRATE) {
                app.runtime.dehydrateFromActionKey(daemon)
            } else {
                app.runtime.packageMaintenance.teardownFromActionKey(daemon)
            }
            return Bundle.EMPTY
        }
        if (method == Endpoints.BRIDGE_METHOD_ACTION_KEY_CLOSE_DOCK) {
            if (role != AppRole.MAIN) throw SecurityException("Action Key requires the Main role")
            val daemon = requireActionKeyDaemon(extras)
            val closed = closeDockOnMainThread(daemon)
            return Bundle().apply { putBoolean(Endpoints.BRIDGE_REPLY_DOCK_CLOSED, closed) }
        }
        if (method != Endpoints.BRIDGE_METHOD_ATTACH) {
            throw UnsupportedOperationException("unsupported bridge method: $method")
        }
        val callerUid = Binder.getCallingUid()
        if (!hasSystemAppId(callerUid)) {
            throw SecurityException("the bridge attach requires app ID ${Endpoints.SYSTEM_APP_ID}")
        }
        val data = extras ?: throw SecurityException("the bridge attach has no extras")
        val binder = data.getBinder(Endpoints.BRIDGE_EXTRA_DAEMON)
            ?: throw SecurityException("the bridge attach has no daemon binder")
        val protocol = requiredInt(data, Endpoints.BRIDGE_EXTRA_PROTOCOL)
        if (protocol != Endpoints.PROTOCOL_VERSION) {
            throw IllegalStateException(
                "the daemon protocol $protocol does not match ${Endpoints.PROTOCOL_VERSION}",
            )
        }
        val pid = requiredInt(data, Endpoints.BRIDGE_EXTRA_PID)
        if (pid <= 0) {
            throw IllegalStateException("the daemon pid $pid is invalid")
        }
        val uid = requiredInt(data, Endpoints.BRIDGE_EXTRA_UID)
        if (uid != callerUid) {
            throw SecurityException("the daemon uid $uid does not match the caller $callerUid")
        }
        val daemon = IDaemonService.Stub.asInterface(binder)
            ?: throw SecurityException("the bridge attach has no daemon service")
        return DaemonRegistry.attaching {
            val reply = buildReply()
            DaemonRegistry.attach(daemon)
            reply
        }
    }

    private fun requireActionKeyDaemon(extras: Bundle?): IDaemonService {
        if (!hasSystemAppId(Binder.getCallingUid())) {
            throw SecurityException("Action Key requires app ID ${Endpoints.SYSTEM_APP_ID}")
        }
        val daemon = DaemonRegistry.daemon()
        if (daemon == null || extras?.getBinder(Endpoints.BRIDGE_EXTRA_DAEMON) != daemon.asBinder()) {
            throw SecurityException("Action Key requires the attached daemon")
        }
        return daemon
    }

    private fun closeDockOnMainThread(daemon: IDaemonService): Boolean {
        val task = FutureTask {
            check(DaemonRegistry.daemon()?.asBinder() == daemon.asBinder()) { "the requesting daemon was replaced" }
            DockActivity.closeFromActionKey()
        }
        val looper = Looper.getMainLooper()
        if (Looper.myLooper() == looper) {
            task.run()
        } else {
            check(Handler(looper).post(task)) { "the App main thread did not accept the Dock request" }
        }
        return try {
            task.get(1, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            task.cancel(false)
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw IllegalStateException("could not close the Dock on the App main thread", failure)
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

    private fun buildReply(): Bundle {
        val appContext = context ?: throw IllegalStateException("the bridge provider has no context")
        val appInfo = appContext.applicationInfo
        val info = selfPackageInfo(appContext)
        val role = AppIdentity.role(appContext)
        val sourceDir = info.applicationInfo?.sourceDir
            ?: throw IllegalStateException("the App has no source directory")
        val source = File(sourceDir)
        if (!source.isFile) {
            throw IllegalStateException("the App APK is missing at $sourceDir")
        }
        val (packageManager, packageInstaller) = packageBinders()
        val digest = apkDigest(source, sourceDir)
        return Bundle().apply {
            putBinder(Endpoints.BRIDGE_REPLY_PACKAGE_MANAGER, packageManager)
            putBinder(Endpoints.BRIDGE_REPLY_PACKAGE_INSTALLER, packageInstaller)
            putBinder(Endpoints.BRIDGE_REPLY_WINDOW_MANAGER, windowManagerBinder())
            activityTaskManagerBinder()?.let {
                putBinder(Endpoints.BRIDGE_REPLY_ACTIVITY_TASK_MANAGER, it)
            }
            putBinder(Endpoints.BRIDGE_REPLY_USAGE_STATS_MANAGER, usageStatsManagerBinder())
            // A 2.1.0 daemon requires both keys to attach, and must attach to be restarted from this
            // APK. Empty values keep it from loading a snapshot library.
            putString(Endpoints.BRIDGE_REPLY_NATIVE_LIBRARY_DIR, "")
            putString(Endpoints.BRIDGE_REPLY_PRIMARY_ABI, "")
            putInt(Endpoints.BRIDGE_REPLY_APP_UID, appInfo.uid)
            putString(Endpoints.BRIDGE_REPLY_PACKAGE, appContext.packageName)
            putString(Endpoints.BRIDGE_REPLY_SOURCE_DIR, sourceDir)
            putString(Endpoints.BRIDGE_REPLY_PROCESS_SOURCE_DIR, processSourceDir)
            putInt(
                Endpoints.BRIDGE_REPLY_VERSION_CODE,
                info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
            putString(Endpoints.BRIDGE_REPLY_VERSION_NAME, info.versionName ?: "")
            putString(Endpoints.BRIDGE_REPLY_SIGNATURE, signingCertificateMd5(info))
            putString(Endpoints.BRIDGE_REPLY_MD5, digest.md5)
            putLong(Endpoints.BRIDGE_REPLY_SIZE, digest.size)
            putString(Endpoints.BRIDGE_REPLY_ROLE, role?.name)
            putInt(Endpoints.BRIDGE_REPLY_USER_ID, AppIdentity.currentUserId())
            putInt(Endpoints.BRIDGE_EXTRA_PROTOCOL, Endpoints.PROTOCOL_VERSION)
            putLong(Endpoints.BRIDGE_REPLY_SESSION, SESSION_ID)
            if (role == AppRole.MAIN) {
                putBoolean(Endpoints.BRIDGE_REPLY_NOT_HYDRATED, mainNotHydrated())
            }
        }
    }

    /**
     * The Main process's persisted `notHydrated` declaration for the attach reply. The product
     * state loads asynchronously, so this waits up to [ATTACH_STATE_WAIT_MS] for it; a timeout
     * fails the attach, which the daemon retries, instead of reporting the empty default state.
     */
    private fun mainNotHydrated(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ATTACH_STATE_WAIT_MS
        while (true) {
            val runtime = mainRuntime()
            if (runtime != null) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining > 0 && runtime.awaitStateLoaded(remaining)) {
                    return runtime.snapshot.state.notHydrated
                }
                throw MainStateNotLoadedException()
            }
            if (SystemClock.elapsedRealtime() >= deadline) throw MainStateNotLoadedException()
            try {
                Thread.sleep(ATTACH_RUNTIME_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw MainStateNotLoadedException()
            }
        }
    }

    /** The Main product runtime, or null while `TekitApplication.onCreate` has not published it. */
    private fun mainRuntime(): ProductRuntime? {
        val app = context?.applicationContext as? TekitApplication ?: return null
        return try {
            app.runtime
        } catch (_: UninitializedPropertyAccessException) {
            null
        }
    }

    /**
     * The Main state did not load in time. A plain runtime failure leaves the daemon's attach
     * loop retrying; it is not the `IllegalStateException` that marks a replaced APK process.
     */
    private class MainStateNotLoadedException :
        RuntimeException("the App state has not loaded; retry the attach")

    /**
     * The APK's size and MD5, computed once per process and source path. Every install puts the
     * package in a new directory, so a replaced APK is always hashed again.
     */
    private fun apkDigest(
        source: File,
        sourceDir: String,
    ): ApkDigest =
        synchronized(digestLock) {
            val size = source.length()
            val cached = cachedDigest
            if (cached != null && cached.sourceDir == sourceDir && cached.size == size) {
                return cached
            }
            ApkDigest(sourceDir, size, md5Hex(source)).also { cachedDigest = it }
        }

    @Suppress("DEPRECATION")
    private fun selfPackageInfo(context: Context): PackageInfo {
        val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
        val packageManager = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            packageManager.getPackageInfo(context.packageName, flags)
        }
    }

    @Suppress("DEPRECATION")
    private fun signingCertificateMd5(info: PackageInfo): String {
        val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()
            ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
            ?: info.signatures?.firstOrNull()
            ?: throw IllegalStateException("${info.packageName} has no signing certificate")
        return md5Hex(signer.toByteArray())
    }

    /** Both hidden package services, obtained from the App's [android.app.ActivityThread]. */
    private fun packageBinders(): Pair<IBinder, IBinder> {
        val thread = reflective("load android.app.ActivityThread") {
            Class.forName("android.app.ActivityThread")
        } as Class<*>
        val packageManager = reflective("call ActivityThread.getPackageManager") {
            thread.getMethod("getPackageManager").invoke(null)
        }
        val packageInstaller = reflective("call IPackageManager.getPackageInstaller") {
            packageManager.javaClass.getMethod("getPackageInstaller").invoke(packageManager)
        }
        return binderOf(packageManager, "IPackageManager") to
            binderOf(packageInstaller, "IPackageInstaller")
    }

    /**
     * The `window` service binder. The daemon's vendor domain cannot look it up, so the App passes
     * it like the package binders; the App can find `window_service` through the base app policy.
     */
    private fun windowManagerBinder(): IBinder {
        val binder = reflective("get the window service") {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, WINDOW_SERVICE)
        }
        return binder as? IBinder
            ?: throw IllegalStateException("the window service is unavailable")
    }

    /**
     * The `activity_task` binder on Android 10+. Android 9 has no such service and the daemon uses
     * `activity` there, so a missing binder is valid.
     */
    private fun activityTaskManagerBinder(): IBinder? = try {
        Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, ACTIVITY_TASK_SERVICE) as? IBinder
    } catch (_: ReflectiveOperationException) {
        null
    }

    /** The `usagestats` binder; the daemon's uid 1000 is authorized by UsageStatsService. */
    private fun usageStatsManagerBinder(): IBinder {
        val binder = reflective("get the usage stats service") {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, USAGE_STATS_SERVICE)
        }
        return binder as? IBinder
            ?: throw IllegalStateException("the usage stats service is unavailable")
    }

    private fun binderOf(service: Any, name: String): IBinder =
        reflective("call $name.asBinder") {
            service.javaClass.getMethod("asBinder").invoke(service)
        } as? IBinder
            ?: throw IllegalStateException("$name.asBinder() did not return a binder")

    private fun reflective(what: String, block: () -> Any?): Any =
        try {
            block() ?: throw IllegalStateException("$what returned null")
        } catch (failure: ReflectiveOperationException) {
            throw IllegalStateException("cannot $what", failure)
        }
    private fun requiredInt(bundle: Bundle, key: String): Int {
        if (!bundle.containsKey(key)) {
            throw SecurityException("the bridge attach has no $key")
        }
        return bundle.getInt(key)
    }

    private companion object {
        const val WINDOW_SERVICE = "window"
        const val ACTIVITY_TASK_SERVICE = "activity_task"
        const val USAGE_STATS_SERVICE = "usagestats"
        /** How long an attach reply waits for Main's asynchronously loaded product state. */
        const val ATTACH_STATE_WAIT_MS = 5_000L
        const val ATTACH_RUNTIME_POLL_MS = 20L
        val SESSION_ID: Long = SecureRandom().nextLong() and Long.MAX_VALUE

        fun md5Hex(file: File): String {
            val digest = MessageDigest.getInstance("MD5")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().toHex()
        }

        fun md5Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("MD5").digest(bytes).toHex()
    }
}

private fun ByteArray.toHex(): String =
    joinToString("") { "%02x".format(it.toInt() and 0xff) }
