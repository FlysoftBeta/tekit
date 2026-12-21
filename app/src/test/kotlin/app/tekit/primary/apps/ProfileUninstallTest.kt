package app.tekit.primary.apps

import android.app.Activity
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ProfileUninstallTest {
    private val target = ProfileApp("example.target", "Target", "1", null)
    private val other = ProfileApp("example.other", "Other", "1", null)
    private val absent = Result.success(ProfileAppInventory(listOf(other), setOf(other.packageName)))
    private val installed = Result.success(
        ProfileAppInventory(listOf(target, other), setOf(target.packageName, other.packageName)),
    )
    private val readFailed = Result.failure<ProfileAppInventory>(IOException("read failed"))

    @Test
    fun anAbsentTargetSettlesOnceEvenIfReinstalledLater() {
        val pending = awaitingReadback()
        assertNull(pending.outcome)

        val settled = pending.readback(absent)
        assertEquals(ProfileUninstallOutcome.REMOVED, settled.outcome)
        assertNull(settled.pendingPackage)
        assertSame(settled, settled.readback(installed))
        assertSame(settled, settled.readback(readFailed))
    }

    @Test
    fun filteringAnInstalledTargetOutOfMyAppsKeepsThePresentOutcome() {
        val filtered = ProfileAppInventory(listOf(other), setOf(target.packageName, other.packageName))

        val settled = awaitingReadback().readback(Result.success(filtered))
        assertEquals(ProfileUninstallOutcome.PRESENT, settled.outcome)
        assertSame(settled, settled.readback(absent))
    }

    @Test
    fun aFailedReadKeepsTheSameTargetUntilAnAuthoritativeRead() {
        val unconfirmed = awaitingReadback().readback(readFailed)
        assertEquals(target.packageName, unconfirmed.pendingPackage)
        assertEquals(ProfileUninstallOutcome.UNCONFIRMED, unconfirmed.outcome)
        assertEquals(ProfileUninstallOutcome.REMOVED, unconfirmed.readback(absent).outcome)
        assertEquals(ProfileUninstallOutcome.PRESENT, unconfirmed.readback(installed).outcome)
    }

    @Test
    fun successWithoutATargetStaysUnconfirmed() {
        val unconfirmed = ProfileUninstall.Idle.receiveActivityResult(Activity.RESULT_OK)
        assertEquals(ProfileUninstallOutcome.UNCONFIRMED, unconfirmed.outcome)
        assertSame(unconfirmed, unconfirmed.readback(absent))
    }

    @Test
    fun onlyAndroidSuccessStartsReadback() {
        val awaitingConfirmation = ProfileUninstall.start(target.packageName)
        assertSame(awaitingConfirmation, awaitingConfirmation.readback(absent))

        val cancelled = awaitingConfirmation.receiveActivityResult(Activity.RESULT_CANCELED)
        val failed = awaitingConfirmation.receiveActivityResult(Activity.RESULT_FIRST_USER)
        assertEquals(ProfileUninstallOutcome.CANCELLED, cancelled.outcome)
        assertEquals(ProfileUninstallOutcome.FAILED, failed.outcome)
        assertSame(cancelled, cancelled.readback(absent))
        assertSame(failed, failed.readback(readFailed))
    }

    private fun awaitingReadback() =
        ProfileUninstall.start(target.packageName).receiveActivityResult(Activity.RESULT_OK)
}
