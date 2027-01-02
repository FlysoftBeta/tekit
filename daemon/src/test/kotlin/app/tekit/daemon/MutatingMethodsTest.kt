package app.tekit.daemon

import app.tekit.protocol.Methods
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MutatingMethodsTest {
    @Test
    fun classifiesEveryMethodOfTheTable() {
        val expected = mapOf(
            Methods.SystemHello.name to false,
            Methods.SystemStatus.name to false,
            Methods.SystemPermissions.name to false,
            Methods.SystemRepair.name to true,
            Methods.SystemPolicy.name to true,
            Methods.SystemPolicyV2.name to true,
            Methods.SystemHydration.name to false,
            Methods.SystemDehydrate.name to true,
            Methods.SystemHydrateApps.name to true,
            Methods.SystemHydrateComplete.name to true,
            Methods.SystemHydrateApply.name to true,
            Methods.SystemHydrateMain.name to true,
            Methods.SystemStartActivity.name to true,
            Methods.SystemReboot.name to true,
            Methods.SystemStop.name to true,
            Methods.SystemRestart.name to true,
            Methods.DisplayBaseline.name to false,
            Methods.DisplayTry.name to true,
            Methods.DisplayConfirm.name to true,
            Methods.DisplayCancel.name to true,
            Methods.DisplayRecover.name to true,
            Methods.IflyLogin.name to false,
            Methods.MdmApps.name to false,
            Methods.MdmRowWrite.name to true,
            Methods.MdmOwnedWrite.name to true,
            Methods.MdmRowDelete.name to true,
            Methods.MdmInstall.name to true,
            Methods.MdmUninstall.name to true,
            Methods.MdmReconcile.name to true,
            Methods.SystemdAppListPlan.name to false,
            Methods.SystemdAppListApply.name to true,
            Methods.UpdateInstall.name to true,
            Methods.UpdateStage.name to false,
            Methods.UpdateCommit.name to true,
            Methods.UpdateCancel.name to false,
            Methods.Teardown.name to true,
            Methods.TeardownExecute.name to true,
            Methods.TasksRecent.name to false,
            Methods.TasksStart.name to false,
            Methods.DockSplitStart.name to true,
            Methods.DockSplitPick.name to true,
            Methods.DockSplitCancel.name to true,
            Methods.DockFollowFocus.name to true,
            Methods.TasksRemove.name to false,
            Methods.UsageForeground.name to false,
        )

        for ((method, mutating) in expected) {
            assertEquals(method, mutating, MutatingMethods.requiresExclusive(method))
        }
    }

    @Test
    fun anUnknownMethodIsNotGated() {
        assertFalse(MutatingMethods.requiresExclusive("unknown.method"))
        assertFalse(MutatingMethods.requiresExclusive(""))
    }
}
