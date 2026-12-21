package app.tekit.ui

import android.app.Activity
import androidx.compose.runtime.saveable.SaverScope
import app.tekit.R
import app.tekit.primary.apps.ProfileAppInventory
import app.tekit.primary.apps.ProfileUninstall
import app.tekit.primary.apps.ProfileUninstallOutcome
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileUninstallMessageTest {
    @Test
    fun messagesRenderThePrimaryOutcomes() {
        assertEquals(R.string.apps_inside_uninstall_done, ProfileUninstallOutcome.REMOVED.messageResource)
        assertEquals(R.string.apps_inside_uninstall_present, ProfileUninstallOutcome.PRESENT.messageResource)
        assertEquals(R.string.apps_inside_uninstall_unknown, ProfileUninstallOutcome.UNCONFIRMED.messageResource)
        assertEquals(R.string.apps_inside_uninstall_cancelled, ProfileUninstallOutcome.CANCELLED.messageResource)
        assertEquals(R.string.apps_inside_uninstall_failed, ProfileUninstallOutcome.FAILED.messageResource)
    }

    @Test
    fun recreationKeepsTheTargetThroughConfirmationAndRetry() {
        val target = "example.target"
        val absent = Result.success(ProfileAppInventory(emptyList(), emptySet()))

        val awaitingConfirmation = saveAndRestore(ProfileUninstall.start(target)).readback(absent)
        assertTrue(awaitingConfirmation.awaitingActivityResult)
        assertEquals(target, awaitingConfirmation.pendingPackage)
        assertNull(awaitingConfirmation.outcome)

        val awaitingReadback = saveAndRestore(awaitingConfirmation.receiveActivityResult(Activity.RESULT_OK))
        assertFalse(awaitingReadback.awaitingActivityResult)
        val retry = saveAndRestore(awaitingReadback.readback(Result.failure(IOException("read failed"))))
        assertEquals(target, retry.pendingPackage)
        assertEquals(ProfileUninstallOutcome.UNCONFIRMED, retry.outcome)

        val settled = saveAndRestore(retry.readback(absent))
        assertNull(settled.pendingPackage)
        assertEquals(ProfileUninstallOutcome.REMOVED, settled.outcome)
    }

    private fun saveAndRestore(state: ProfileUninstall): ProfileUninstall = with(ProfileUninstallSaver) {
        val scope = object : SaverScope {
            override fun canBeSaved(value: Any): Boolean = value is String || value is Boolean
        }
        val saved = requireNotNull(scope.save(state))
        requireNotNull(restore(saved))
    }
}
