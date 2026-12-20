package app.tekit.ui

import android.app.Activity
import androidx.compose.runtime.saveable.SaverScope
import app.tekit.R
import app.tekit.primary.apps.ProfileApp
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileUninstallMessageTest {
    private val target = ProfileApp("example.target", "Target", "1", null)
    private val other = ProfileApp("example.other", "Other", "1", null)

    @Test
    fun aSettledUninstallSurvivesLaterRefreshesAfterReinstall() {
        val pending = ProfileUninstall.start(target.packageName).receiveActivityResult(Activity.RESULT_OK)
        assertNull(pending.message)

        val settled = pending.readback(Result.success(listOf(other)))
        assertEquals(R.string.apps_inside_uninstall_done, settled.message)
        assertEquals(settled.message, settled.readback(Result.success(listOf(target, other))).message)
        assertEquals(settled.message, settled.readback(Result.failure(IOException())).message)
    }

    @Test
    fun firstSuccessfulReadbackSettlesTheTargetAsPresent() {
        val pending = ProfileUninstall.start(target.packageName).receiveActivityResult(Activity.RESULT_OK)
        val settled = pending.readback(Result.success(listOf(target, other)))
        assertEquals(R.string.apps_inside_uninstall_present, settled.message)
        assertEquals(settled.message, settled.readback(Result.success(listOf(other))).message)
    }

    @Test
    fun aFailedReadCanBeRetriedForTheSamePackage() {
        val pending = ProfileUninstall.start(target.packageName).receiveActivityResult(Activity.RESULT_OK)
        val unconfirmed = pending.readback(Result.failure(IOException("read failed")))
        assertEquals(R.string.apps_inside_uninstall_unknown, unconfirmed.message)
        assertEquals(
            R.string.apps_inside_uninstall_done,
            unconfirmed.readback(Result.success(listOf(other))).message,
        )
        assertEquals(
            R.string.apps_inside_uninstall_present,
            unconfirmed.readback(Result.success(listOf(target, other))).message,
        )
    }

    @Test
    fun okWithAnUnknownTargetStaysUnconfirmed() {
        val unconfirmed = ProfileUninstall.Idle.receiveActivityResult(Activity.RESULT_OK)
        assertEquals(R.string.apps_inside_uninstall_unknown, unconfirmed.message)
        assertEquals(unconfirmed.message, unconfirmed.readback(Result.success(emptyList())).message)
    }

    @Test
    fun cancellationAndFailureFollowTheActivityResult() {
        val pending = ProfileUninstall.start(target.packageName)
        val cancelled = pending.receiveActivityResult(Activity.RESULT_CANCELED)
        val failed = pending.receiveActivityResult(Activity.RESULT_FIRST_USER)
        assertEquals(R.string.apps_inside_uninstall_cancelled, cancelled.message)
        assertEquals(R.string.apps_inside_uninstall_failed, failed.message)
        assertEquals(cancelled.message, cancelled.readback(Result.success(listOf(other))).message)
        assertEquals(failed.message, failed.readback(Result.failure(IOException())).message)
    }

    @Test
    fun restoredStateWaitsForTheReceiptAndThenKeepsTheOutcome() {
        val restored = saveAndRestore(ProfileUninstall.start(target.packageName))
        val pending = restored.readback(Result.success(listOf(other)))
        assertEquals(true, pending.awaitingActivityResult)
        assertNull(pending.message)

        val confirmedBySystem = saveAndRestore(pending.receiveActivityResult(Activity.RESULT_OK))
        assertEquals(false, confirmedBySystem.awaitingActivityResult)
        val settled = saveAndRestore(confirmedBySystem.readback(Result.success(listOf(other))))
        assertEquals(
            R.string.apps_inside_uninstall_done,
            settled.readback(Result.success(listOf(target, other))).message,
        )
    }

    private fun saveAndRestore(state: ProfileUninstall): ProfileUninstall = with(ProfileUninstall.Saver) {
        val scope = object : SaverScope {
            override fun canBeSaved(value: Any): Boolean = value is String || value is Boolean || value is Int
        }
        val saved = requireNotNull(scope.save(state))
        requireNotNull(restore(saved))
    }
}
