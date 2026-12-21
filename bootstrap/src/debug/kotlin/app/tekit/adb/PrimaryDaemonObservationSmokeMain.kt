package app.tekit.adb

import android.os.Build
import android.os.Looper
import android.os.Process
import app.tekit.protocol.Endpoints
import kotlin.system.exitProcess

/** Observes the Primary session as ADB shell during the Android 9 bridge smoke. */
object PrimaryDaemonObservationSmokeMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        try {
            check(BuildConfig.DEBUG) { "The Primary observation smoke requires a Debug APK" }
            check(
                Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                    Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64",
            ) { "The Primary observation smoke requires an Android 9 x86_64 emulator" }
            check(Process.myUid() == Endpoints.SHELL_UID) { "The Primary observation smoke requires the ADB shell UID" }
            check(args.size == 2) { "Expected a managed profile user ID and an observation phase" }
            val userId = checkNotNull(Endpoints.parseManagedProfileUserId(args[0])) {
                "Expected a managed profile user ID"
            }
            val phase = args[1]
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val provider = ShellProvider(Endpoints.PRIMARY_STARTUP_AUTHORITY, userId)
            val productVersion = BuildConfig.PRODUCT_VERSION
            fun query(version: String) = provider.call(Endpoints.PRIMARY_DAEMON_SESSION_METHOD, version)
            when (phase) {
                "OFFLINE", "WITHDRAWN" -> check(query(productVersion) == null) {
                    "Expected no Daemon session during $phase for user $userId"
                }
                "READY" -> {
                    check(PrimaryDaemonObservation(userId).awaitReady(30_000)) {
                        "Bootstrap did not observe a ready Daemon session for user $userId"
                    }
                    check(query("$productVersion-invalid") == null) {
                        "Primary reported a ready Daemon session for a mismatched product version"
                    }
                    val reply = checkNotNull(query(productVersion)) {
                        "Primary stopped reporting the ready session during the version check"
                    }
                    requireDaemonSessionReady(reply.keySet(), userId) { reply[it] }
                }
                else -> error("Expected an observation phase of OFFLINE, READY or WITHDRAWN")
            }
            println("TEKIT_DAEMON_OBSERVATION_${phase}_OK user=$userId productVersion=$productVersion")
        } catch (failure: Throwable) {
            failure.printStackTrace(System.err)
            exitProcess(1)
        }
        exitProcess(0)
    }
}
