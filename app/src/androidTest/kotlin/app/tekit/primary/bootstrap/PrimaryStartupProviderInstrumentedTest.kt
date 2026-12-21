package app.tekit.primary.bootstrap

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.BuildConfig
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class PrimaryStartupProviderInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val provider = Uri.parse("content://${Endpoints.PRIMARY_STARTUP_AUTHORITY}")

    @Test
    fun appCallerIsRejectedByTheStartupProvider() {
        val denied = assertThrows(SecurityException::class.java) {
            instrumentation.targetContext.contentResolver.call(provider, Endpoints.PRIMARY_STARTUP_METHOD, null, null)
        }
        assertEquals("Primary startup receipts require the shell UID", denied.message)
    }

    @Test
    fun appCallerCannotReadDaemonReadiness() {
        val denied = assertThrows(SecurityException::class.java) {
            instrumentation.targetContext.contentResolver.call(
                provider,
                Endpoints.PRIMARY_DAEMON_SESSION_METHOD,
                BuildConfig.PRODUCT_VERSION,
                null,
            )
        }
        assertEquals("Primary daemon readiness requires the shell UID", denied.message)
    }

    @Test
    fun shellCanReadProviderAndWrongUserGetsNoReceipt() {
        // This AVD runs the app in user 0. The receipt models a separate Primary user.
        assertEquals(0, currentUserId())
        val primaryUser = 10
        val version = BuildConfig.PRODUCT_VERSION
        val request = PrimaryStartupRequest.newToken(primaryUser, version)
        val command = "content call --uri $provider --method ${Endpoints.PRIMARY_STARTUP_METHOD} --arg $request"

        assertEquals("Result: null", shell(command))

        val owner = PrimaryStartupReceipt.begin(request, SystemClock.elapsedRealtime())
        PrimaryStartupReceipt.publish(owner, SystemClock.elapsedRealtime())
        assertEquals(
            PrimaryStartupReceipt.Outcome.READY,
            PrimaryStartupReceipt.read(request, primaryUser, version, SystemClock.elapsedRealtime()),
        )
        assertEquals("Result: null", shell(command))
    }

    @Test
    fun shellGetsNoDaemonReadinessFromMainUser() {
        assertEquals(Endpoints.USER_ID, currentUserId())
        val command = "content call --user ${Endpoints.USER_ID} --uri $provider " +
            "--method ${Endpoints.PRIMARY_DAEMON_SESSION_METHOD} --arg ${BuildConfig.PRODUCT_VERSION}"
        assertEquals("Result: null", shell(command))
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
}
