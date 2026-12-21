package app.tekit.daemon

import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.SystemContext
import app.tekit.protocol.Endpoints
import kotlin.system.exitProcess

/** Checks daemon target selection, Primary bridge version rejection, and App sessions on a disposable emulator. */
object BridgeVersionSmokeMain {
    /** Holds the production instance lock until the fixture process exits. */
    private lateinit var lock: DaemonLock

    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        try {
            check(BuildConfig.DEBUG) { "The bridge version smoke requires a Debug APK" }
            check(
                Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                    Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64",
            ) { "The bridge version smoke requires an Android 9 x86_64 emulator" }
            check(Process.myUid() == Endpoints.SYSTEM_UID) { "The bridge version smoke requires the system UID" }
            val bothUsers = args.size == 2 && args[1] == "--both-users"
            val bootArgs = if (bothUsers) arrayOf("boot", args[0]) else arrayOf("boot", *args)
            val userId = checkNotNull(DaemonMain.parseTargetUserId(bootArgs)) {
                "Expected one managed profile user ID"
            }
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val system = SystemContext.create()
            val client = ProviderClient()
            val mainSettings = SettingsStore(client, Endpoints.USER_ID)
            DaemonTarget.requireSelected(userId, system, mainSettings)
            lock = checkNotNull(DaemonLock.acquire()) { "The instance lock is already held" }
            println("TEKIT_BRIDGE_TARGET_OK user=$userId productVersion=${DaemonVersion.productVersion}")
            verifyRejectedVersions(client, userId)
            println("TEKIT_BRIDGE_VERSION_OK user=$userId productVersion=${DaemonVersion.productVersion}")
            DaemonTarget.requireSelected(userId, system, mainSettings)
            PrimaryHandshakeSmoke.verify(client, userId, bothUsers)
            if (!bothUsers) {
                println("TEKIT_BRIDGE_INSTALL_OK user=$userId productVersion=${DaemonVersion.productVersion}")
            }
            println("TEKIT_BRIDGE_HANDSHAKE_OK user=$userId productVersion=${DaemonVersion.productVersion}")
            if (bothUsers) {
                println("TEKIT_BRIDGE_USERS_OK user=$userId productVersion=${DaemonVersion.productVersion}")
            }
        } catch (failure: Throwable) {
            failure.printStackTrace(System.err)
            exitProcess(1)
        }
        exitProcess(0)
    }

    private fun verifyRejectedVersions(client: ProviderClient, userId: Int) {
        val productVersion = DaemonVersion.productVersion
        check(productVersion.isNotBlank() && productVersion != INVALID_PRODUCT_VERSION) {
            "The compiled product version must differ from the invalid test value"
        }
        val caller = Bundle().apply {
            putBinder(Endpoints.BRIDGE_EXTRA_DAEMON, Binder())
            putInt(Endpoints.BRIDGE_EXTRA_PID, Process.myPid())
            putInt(Endpoints.BRIDGE_EXTRA_UID, Process.myUid())
        }
        val versionKey = Endpoints.BRIDGE_REPLY_PRODUCT_VERSION
        client.withProvider(Endpoints.BRIDGE_AUTHORITY, userId) { provider ->
            for (version in listOf(null, INVALID_PRODUCT_VERSION)) {
                val extras = Bundle(caller).apply {
                    if (version != null) putString(Endpoints.BRIDGE_EXTRA_PRODUCT_VERSION, version)
                }
                val reply = client.call(
                    provider, Endpoints.BRIDGE_AUTHORITY, Endpoints.BRIDGE_METHOD_ATTACH, null, extras,
                ) ?: error("The bridge returned no reply for productVersion=$version")
                val keys = reply.keySet()
                check(keys == setOf(versionKey)) {
                    "Unexpected bridge reply keys for productVersion=$version: $keys"
                }
                val reportedVersion = reply.getString(versionKey)
                check(reportedVersion == productVersion) {
                    "The bridge returned productVersion=$reportedVersion for productVersion=$version, expected $productVersion"
                }
            }
        }
    }

    private const val INVALID_PRODUCT_VERSION = "INVALID"
}
