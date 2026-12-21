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
import android.os.IBinder
import app.tekit.bridge.IDaemonService
import app.tekit.ipc.DaemonAttachAccess
import app.tekit.ipc.DaemonRegistry
import app.tekit.ipc.DaemonVersionCheck
import app.tekit.protocol.Endpoints
import java.io.File
import java.security.MessageDigest

/**
 * The App's exported bridge: tekit-daemon attaches here and receives everything it needs to operate.
 *
 * Only UID 1000 may call `attach`. Both processes verify the product version before publishing
 * either side of the session. The reply carries the system service binders and installed APK
 * metadata from [PackageManager].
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
        val callerUid = Binder.getCallingUid()
        DaemonAttachAccess.requireSystemCaller(callerUid)
        return when (method) {
            Endpoints.BRIDGE_METHOD_ATTACH -> attach(extras, Binder.getCallingPid(), callerUid)
            else -> throw UnsupportedOperationException("unsupported bridge method: $method")
        }
    }

    private fun attach(extras: Bundle?, callerPid: Int, callerUid: Int): Bundle {
        val managementAccessEpoch = DaemonRegistry.currentManagementAccessEpoch()
        val data = extras ?: throw SecurityException("the bridge attach has no extras")
        DaemonAttachAccess.requireMatchingCaller(
            pid = requiredInt(data, Endpoints.BRIDGE_EXTRA_PID),
            uid = requiredInt(data, Endpoints.BRIDGE_EXTRA_UID),
            callerPid = callerPid,
            callerUid = callerUid,
        )
        val binder = data.getBinder(Endpoints.BRIDGE_EXTRA_DAEMON)
            ?: throw SecurityException("the bridge attach has no daemon binder")
        val appContext = context ?: throw IllegalStateException("the bridge provider has no context")
        val info = selfPackageInfo(appContext)
        val sourceDir = info.applicationInfo?.sourceDir
            ?: throw IllegalStateException("the App has no source directory")
        if (processSourceDir != sourceDir || info.longVersionCode != BuildConfig.VERSION_CODE.toLong()) {
            throw IllegalStateException("the App process runs $processSourceDir, installed APK is $sourceDir")
        }
        if (!DaemonVersionCheck.matches(data.getString(Endpoints.BRIDGE_EXTRA_PRODUCT_VERSION))) {
            return Bundle().apply {
                putString(Endpoints.BRIDGE_REPLY_PRODUCT_VERSION, BuildConfig.PRODUCT_VERSION)
            }
        }
        requireAttachTarget(appContext)
        val daemon = IDaemonService.Stub.asInterface(binder)
            ?: throw SecurityException("the bridge attach has no daemon service")
        return DaemonRegistry.attaching {
            val source = File(sourceDir)
            if (!source.isFile) {
                throw IllegalStateException("the App APK is missing at $sourceDir")
            }
            val digest = apkDigest(source, sourceDir)
            val reply = buildReply(appContext, info, sourceDir, digest)
            requireAttachTarget(appContext)
            DaemonRegistry.attach(daemon, managementAccessEpoch)
            reply
        }
    }

    private fun requireAttachTarget(context: Context) {
        val role = (context.applicationContext as? TekitApplication)?.role ?: RuntimeRole.UNSUPPORTED
        val identity = Binder.clearCallingIdentity()
        val allowed = try {
            val authority = ManagementAuthority(context)
            DaemonAttachAccess.targetAllowed(
                role,
                primaryAllowed = authority::primaryAllowed,
                companionAllowed = authority::companionAllowed,
            )
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        if (!allowed) throw SecurityException("daemon attach is unavailable for this App runtime")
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

    private fun buildReply(
        appContext: Context,
        info: PackageInfo,
        sourceDir: String,
        digest: ApkDigest,
    ): Bundle {
        val (packageManager, packageInstaller) = packageBinders()
        return Bundle().apply {
            putBinder(Endpoints.BRIDGE_REPLY_PACKAGE_MANAGER, packageManager)
            putBinder(Endpoints.BRIDGE_REPLY_PACKAGE_INSTALLER, packageInstaller)
            putBinder(Endpoints.BRIDGE_REPLY_WINDOW_MANAGER, windowManagerBinder())
            activityTaskManagerBinder()?.let {
                putBinder(Endpoints.BRIDGE_REPLY_ACTIVITY_TASK_MANAGER, it)
            }
            putBinder(Endpoints.BRIDGE_REPLY_USAGE_STATS_MANAGER, usageStatsManagerBinder())
            putInt(Endpoints.BRIDGE_REPLY_APP_UID, appContext.applicationInfo.uid)
            putInt(Endpoints.BRIDGE_REPLY_APP_USER_ID, currentUserId())
            putString(Endpoints.BRIDGE_REPLY_PACKAGE, appContext.packageName)
            putString(Endpoints.BRIDGE_REPLY_SOURCE_DIR, sourceDir)
            putString(Endpoints.BRIDGE_REPLY_PROCESS_SOURCE_DIR, processSourceDir)
            putInt(Endpoints.BRIDGE_REPLY_VERSION_CODE, BuildConfig.VERSION_CODE)
            putString(Endpoints.BRIDGE_REPLY_PRODUCT_VERSION, BuildConfig.PRODUCT_VERSION)
            putString(Endpoints.BRIDGE_REPLY_VERSION_NAME, info.versionName ?: "")
            putString(Endpoints.BRIDGE_REPLY_SIGNATURE, signingCertificateMd5(info))
            putString(Endpoints.BRIDGE_REPLY_MD5, digest.md5)
            putLong(Endpoints.BRIDGE_REPLY_SIZE, digest.size)
        }
    }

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
