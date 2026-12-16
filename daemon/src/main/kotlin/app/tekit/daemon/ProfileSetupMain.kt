package app.tekit.daemon

import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.profile.PROFILE_SETUP_READY_TIMEOUT_MS
import app.tekit.daemon.profile.ProfileDevices
import app.tekit.daemon.profile.ProfileSetup
import app.tekit.daemon.profile.ProfileSetupArgs
import app.tekit.daemon.profile.ProfileSetupPackages
import app.tekit.daemon.profile.ProfileSetupResult
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.SystemContext
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

/**
 * The uid 1000 one-shot helper that creates or adopts the main user's managed profile before the
 * App runs.
 *
 * The adb bootstrap starts it with `app_process` from the installed App APK:
 * `app.tekit.daemon.ProfileSetupMain --packages <file> --result <path>`. The packages file lists
 * one system package name per line. On success the result file contains `userId=<id>`; on failure
 * it contains `error=<reason>` where the result path is known. The helper uses the system Context
 * directly, never the App session or bridge, and never sets or queries a profile owner.
 */
object ProfileSetupMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val parsed = ProfileSetupArgs.parse(args)
        if (parsed == null) {
            val reason = "invalid arguments: ${args.joinToString(" ")}"
            Log.e(TAG, reason)
            writeFailure(ProfileSetupArgs.resultPathOf(args), reason)
            exitProcess(1)
        }
        if (Process.myUid() != Endpoints.SYSTEM_UID) {
            val reason = "expected uid ${Endpoints.SYSTEM_UID}, running as uid ${Process.myUid()}"
            Log.e(TAG, reason)
            writeFailure(parsed.resultPath, reason)
            exitProcess(1)
        }
        try {
            if (Looper.getMainLooper() == null) {
                Looper.prepareMainLooper()
            }
            val systemContext = SystemContext.create()
            val providers = ProviderClient()
            val settings = SettingsStore(providers, Endpoints.USER_ID)
            val packageList = readPackages(parsed.packagesPath)
            val setup = ProfileSetup(
                devices = ProfileDevices(systemContext),
                readMarker = { settings.global(Endpoints.MANAGED_PROFILE_USER_KEY) },
                writeMarker = { value ->
                    settings.putGlobal(Endpoints.MANAGED_PROFILE_USER_KEY, value)
                },
                disallowedPackages = { ProfileSetupPackages.disallowedPackages(packageList) },
                now = SystemClock::uptimeMillis,
                sleep = SystemClock::sleep,
                timeoutMs = PROFILE_SETUP_READY_TIMEOUT_MS,
            )
            val userId = setup.run()
            writeSuccess(parsed.resultPath, userId)
            Log.i(TAG, "managed profile $userId is running and unlocked")
            exitProcess(0)
        } catch (failure: Throwable) {
            val reason = failure.message?.takeIf { it.isNotBlank() } ?: failure.describe()
            Log.e(TAG, "managed profile setup failed: $reason", failure)
            writeFailure(parsed.resultPath, reason)
            exitProcess(1)
        }
    }

    private fun readPackages(path: String): String {
        val file = File(path)
        return try {
            file.readText()
        } catch (failure: IOException) {
            throw IllegalStateException(
                "could not read the packages file $path: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw IllegalStateException(
                "not allowed to read the packages file $path: ${failure.describe()}",
                failure,
            )
        }
    }

    private fun writeSuccess(path: String, userId: Int) {
        writeResult(path, ProfileSetupResult.success(userId))
    }

    private fun writeFailure(path: String?, reason: String) {
        if (path == null) {
            return
        }
        try {
            writeResult(path, ProfileSetupResult.failure(reason))
        } catch (failure: Throwable) {
            Log.e(TAG, "could not write the failure result to $path: ${failure.describe()}", failure)
        }
    }

    private fun writeResult(path: String, content: String) {
        try {
            File(path).writeText(content)
        } catch (failure: IOException) {
            throw IllegalStateException(
                "could not write the result file $path: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw IllegalStateException(
                "not allowed to write the result file $path: ${failure.describe()}",
                failure,
            )
        }
    }

    private const val TAG = "tekit-profile-setup"
}
