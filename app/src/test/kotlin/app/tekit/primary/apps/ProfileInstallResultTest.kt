package app.tekit.primary.apps

import android.content.pm.PackageInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileInstallResultTest {
    @Test
    fun android9PendingCallbackCanOmitThePackageName() {
        requireProfileInstallIdentity(42, "example.app", reportedSessionId = 42, reportedPackageName = null)
    }

    @Test
    fun optionalCallbackIdentityMayBeAbsentOrMatchTheSubmission() {
        requireProfileInstallIdentity(42, "example.app", reportedSessionId = null, reportedPackageName = null)
        requireProfileInstallIdentity(42, "example.app", reportedSessionId = null, reportedPackageName = "example.app")
        requireProfileInstallIdentity(42, "example.app", reportedSessionId = 42, reportedPackageName = "example.app")
    }

    @Test
    fun conflictingCallbackIdentityLeavesTheInstallUnconfirmed() {
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            requireProfileInstallIdentity(42, "example.app", reportedSessionId = 43, reportedPackageName = "example.app")
        }
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            requireProfileInstallIdentity(42, "example.app", reportedSessionId = 42, reportedPackageName = "other.app")
        }
    }

    @Test
    fun malformedCallbackIdentityLeavesTheInstallUnconfirmed() {
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            requireProfileInstallIdentity(42, "example.app", reportedSessionId = "42", reportedPackageName = null)
        }
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            requireProfileInstallIdentity(42, "example.app", reportedSessionId = null, reportedPackageName = 1)
        }
    }

    @Test
    fun installedSplitNamesMustMatchTheSelectionInAnyOrder() {
        val apk = LocalApk("example.app", 7L, "1.7", "signature", "digest", 1L, "Example")
        val selected = setOf("feature", "feature.config.en")
        val installed = InstalledProfilePackage(apk.packageName, apk.longVersionCode, selected.reversed())

        apk.confirmProfileInstall(selected) { installed }

        val mismatches = listOf(
            null,
            listOf("feature"),
            listOf("feature", "feature.config.de"),
            listOf("feature", "feature.config.en", "feature.config.de"),
        )
        for (splits in mismatches) {
            assertThrows(ProfileInstallUnconfirmedException::class.java) {
                apk.confirmProfileInstall(selected) { installed.copy(splitNames = splits) }
            }
        }
        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            apk.confirmProfileInstall(emptySet()) { installed }
        }
    }

    @Test(timeout = 5_000L)
    fun aMissingInstallerCallbackLeavesTheInstallUnconfirmed() {
        val results = Channel<Int>()

        assertThrows(ProfileInstallUnconfirmedException::class.java) {
            runBlocking { results.awaitProfileInstallCallback(timeoutMs = 1L) }
        }
    }

    @Test(timeout = 5_000L)
    fun anInstallerAbortCallbackReportsCancellation() = runBlocking {
        val results = Channel<Int>()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { results.awaitProfileInstallCallback() }

        results.send(PackageInstaller.STATUS_FAILURE_ABORTED)

        assertEquals(ProfileInstallFailure.CANCELLED, profileInstallFailure(awaiting.await()))
    }

    @Test(timeout = 5_000L)
    fun cancellingTheCallbackWaitPreservesCoroutineCancellation() = runBlocking {
        val results = Channel<Int>()
        val outcome = CompletableDeferred<Throwable?>()
        val awaiting = launch(start = CoroutineStart.UNDISPATCHED) {
            outcome.complete(runCatching { results.awaitProfileInstallCallback() }.exceptionOrNull())
        }

        awaiting.cancel(CancellationException("install window closed"))

        val failure = outcome.await()
        assertTrue(failure is CancellationException)
        assertEquals("install window closed", failure?.message)
    }
}
