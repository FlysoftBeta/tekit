package app.tekit

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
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
import app.tekit.protocol.Endpoints
import app.tekit.vpn.ConnectionOwners
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The App's exported bridge: tekit-daemon attaches here and receives everything it needs to operate.
 *
 * Only UID 1000 may call the bridge methods: `attach` carries the package service binders and the
 * current App APK metadata, `profileOwner` answers the owner of one profile user through the
 * App's own DevicePolicyManager, and `resolveOwner` resolves one connection owner through the
 * main-user [ConnectionOwners]. The daemon validates every key, so the key set is exactly the
 * frozen bridge contract and nothing else. Package facts are read through the public
 * [PackageManager]; the two hidden package binders and the hidden
 * `DevicePolicyManager.getProfileOwnerAsUser(int)` are reached by reflection only.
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

    /** The main-user resolver for [resolveOwner], created once and kept for this process lifetime. */
    private val connectionOwners: ConnectionOwners by lazy {
        val appContext = context?.applicationContext
            ?: throw IllegalStateException("the bridge provider has no context")
        ConnectionOwners(appContext)
    }

    override fun onCreate(): Boolean {
        processSourceDir = context?.applicationInfo?.sourceDir.orEmpty()
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callerUid = Binder.getCallingUid()
        if (callerUid != Endpoints.SYSTEM_UID) {
            throw SecurityException("the bridge method $method requires UID ${Endpoints.SYSTEM_UID}")
        }
        return when (method) {
            Endpoints.BRIDGE_METHOD_ATTACH -> attach(extras)
            Endpoints.BRIDGE_METHOD_PROFILE_OWNER -> profileOwner(extras)
            Endpoints.BRIDGE_METHOD_RESOLVE_OWNER -> resolveOwner(extras)
            else -> throw UnsupportedOperationException("unsupported bridge method: $method")
        }
    }

    private fun attach(extras: Bundle?): Bundle {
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
        if (uid != Binder.getCallingUid()) {
            throw SecurityException("the daemon uid $uid does not match the caller ${Binder.getCallingUid()}")
        }
        val daemon = IDaemonService.Stub.asInterface(binder)
            ?: throw SecurityException("the bridge attach has no daemon service")
        return DaemonRegistry.attaching {
            val reply = buildReply()
            DaemonRegistry.attach(daemon)
            reply
        }
    }

    /**
     * Answers one profile owner query for the daemon. The daemon's vendor domain may not be
     * allowed to look up `device_policy`, so it asks the App, which uses its own
     * `DevicePolicyManager`.
     *
     * The hidden `getProfileOwnerAsUser(int)` returns null both for "no owner" and for a DPM whose
     * service binder is missing, so the service is checked first: a missing service, a failed
     * reflection or a refused call answers `ownerKnown=false`, never "no owner". A successful
     * query answers `ownerKnown=true` and omits the owner key when the profile has no owner.
     */
    private fun profileOwner(extras: Bundle?): Bundle {
        val data = extras ?: throw SecurityException("the profile owner query has no extras")
        val userId = requiredInt(data, Endpoints.BRIDGE_EXTRA_PROFILE_USER_ID)
        return try {
            val service = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, DEVICE_POLICY_SERVICE) as? IBinder
            val appContext = context
            val manager = appContext?.getSystemService(DevicePolicyManager::class.java)
            if (service == null || manager == null) {
                ownerUnknown()
            } else {
                val owner = manager.javaClass
                    .getMethod("getProfileOwnerAsUser", Int::class.javaPrimitiveType)
                    .invoke(manager, userId) as? ComponentName
                Bundle().apply {
                    putBoolean(Endpoints.BRIDGE_REPLY_PROFILE_OWNER_KNOWN, true)
                    owner?.let { putString(Endpoints.BRIDGE_REPLY_PROFILE_OWNER, it.flattenToString()) }
                }
            }
        } catch (failure: ReflectiveOperationException) {
            ownerUnknown()
        } catch (failure: RuntimeException) {
            ownerUnknown()
        } catch (failure: LinkageError) {
            ownerUnknown()
        }
    }

    private fun ownerUnknown(): Bundle = Bundle().apply {
        putBoolean(Endpoints.BRIDGE_REPLY_PROFILE_OWNER_KNOWN, false)
    }

    /**
     * Resolves one connection owner for the daemon through the main-user [ConnectionOwners].
     *
     * The source and target addresses come from the bridge extras. A missing or malformed extra, an
     * invalid address and a failed lookup answer an empty Bundle; the owner key is present only
     * when a package is resolved.
     */
    private fun resolveOwner(extras: Bundle?): Bundle {
        val data = extras ?: return Bundle()
        return try {
            val protocol = ownerInt(data, Endpoints.BRIDGE_EXTRA_OWNER_PROTOCOL)
            val sourceIp = ownerString(data, Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_IP)
            val sourcePort = ownerInt(data, Endpoints.BRIDGE_EXTRA_OWNER_SOURCE_PORT)
            val targetIp = ownerString(data, Endpoints.BRIDGE_EXTRA_OWNER_TARGET_IP)
            val targetPort = ownerInt(data, Endpoints.BRIDGE_EXTRA_OWNER_TARGET_PORT)
            val owner = connectionOwners.resolve(
                protocol,
                InetSocketAddress(InetAddress.getByName(sourceIp), sourcePort),
                InetSocketAddress(InetAddress.getByName(targetIp), targetPort),
            )
            Bundle().apply {
                owner?.takeIf { it.isNotBlank() }?.let {
                    putString(Endpoints.BRIDGE_REPLY_OWNER, it)
                }
            }
        } catch (failure: Exception) {
            Bundle()
        } catch (failure: LinkageError) {
            Bundle()
        }
    }

    private fun ownerInt(bundle: Bundle, key: String): Int =
        if (bundle.containsKey(key)) {
            bundle.getInt(key)
        } else {
            throw SecurityException("the bridge owner query has no $key")
        }

    private fun ownerString(bundle: Bundle, key: String): String =
        if (bundle.containsKey(key)) {
            bundle.getString(key)
                ?: throw SecurityException("the bridge owner query has no $key")
        } else {
            throw SecurityException("the bridge owner query has no $key")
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
            putInt(Endpoints.BRIDGE_REPLY_APP_USER_ID, currentUserId())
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
            putInt(Endpoints.BRIDGE_EXTRA_PROTOCOL, Endpoints.PROTOCOL_VERSION)
            putLong(Endpoints.BRIDGE_REPLY_SESSION, SESSION_ID)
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
        const val DEVICE_POLICY_SERVICE = "device_policy"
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
