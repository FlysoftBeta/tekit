package app.tekit.daemon

import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import app.tekit.daemon.profile.ProfileDevices
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SystemContext
import app.tekit.protocol.Endpoints
import kotlin.system.exitProcess

/** Checks Primary Bridge version rejection and readiness on a disposable emulator. */
object BridgeVersionSmokeMain {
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
            val userId = checkNotNull(Endpoints.parseManagedProfileUserId(args.singleOrNull())) {
                "Expected one managed profile user ID"
            }
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val profiles = ProfileDevices(SystemContext.create()).profiles(Endpoints.USER_ID)
            check(profiles.any { it.userId == userId && it.managed }) {
                "User $userId is not a managed profile of user ${Endpoints.USER_ID}"
            }
            val client = ProviderClient()
            verifyRejectedVersions(client, userId)
            println("TEKIT_BRIDGE_VERSION_OK user=$userId productVersion=${DaemonVersion.productVersion}")
            PrimaryHandshakeSmoke.verify(client, userId)
            println("TEKIT_BRIDGE_HANDSHAKE_OK user=$userId productVersion=${DaemonVersion.productVersion}")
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
