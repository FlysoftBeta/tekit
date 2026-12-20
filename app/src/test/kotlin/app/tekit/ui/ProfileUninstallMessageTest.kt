package app.tekit.ui

import android.app.Activity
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
    fun okRequiresTheTargetToBeAbsentFromTheRefreshedList() {
        assertNull(profileUninstallMessage(Activity.RESULT_OK, target.packageName, null))
        assertEquals(
            R.string.apps_inside_uninstall_present,
            profileUninstallMessage(Activity.RESULT_OK, target.packageName, Result.success(listOf(target, other))),
        )
        assertEquals(
            R.string.apps_inside_uninstall_done,
            profileUninstallMessage(Activity.RESULT_OK, target.packageName, Result.success(listOf(other))),
        )
    }

    @Test
    fun okWithAnUnknownTargetOrAFailedReadIsUnconfirmed() {
        assertEquals(
            R.string.apps_inside_uninstall_unknown,
            profileUninstallMessage(Activity.RESULT_OK, null, Result.success(emptyList())),
        )
        assertEquals(
            R.string.apps_inside_uninstall_unknown,
            profileUninstallMessage(Activity.RESULT_OK, target.packageName, Result.failure(IOException("read failed"))),
        )
    }

    @Test
    fun cancellationAndFailureFollowTheActivityResult() {
        val refreshedApps = Result.success(listOf(other))
        assertEquals(
            R.string.apps_inside_uninstall_cancelled,
            profileUninstallMessage(Activity.RESULT_CANCELED, target.packageName, refreshedApps),
        )
        assertEquals(
            R.string.apps_inside_uninstall_cancelled,
            profileUninstallMessage(Activity.RESULT_CANCELED, target.packageName, Result.failure(IOException())),
        )
        assertEquals(
            R.string.apps_inside_uninstall_failed,
            profileUninstallMessage(Activity.RESULT_FIRST_USER, target.packageName, refreshedApps),
        )
    }
}
