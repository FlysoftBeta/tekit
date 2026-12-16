package app.tekit.daemon

import app.tekit.protocol.Methods
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionMethodsTest {
    @Test
    fun allowsTheTwoLifecycleQueries() {
        assertTrue(CompanionMethods.allows(Methods.SystemHello.name))
        assertTrue(CompanionMethods.allows(Methods.SystemStatus.name))
    }

    @Test
    fun allowlistIsExactlyTheTwoLifecycleQueries() {
        for ((method, allowed) in expected) {
            assertEquals(method, allowed, CompanionMethods.allows(method))
        }
    }

    @Test
    fun unknownMethodIsNotAllowed() {
        assertFalse(CompanionMethods.allows("unknown.method"))
        assertFalse(CompanionMethods.allows(Methods.SystemHello.name.uppercase()))
    }

    private companion object {
        val expected = mapOf(
            Methods.SystemHello.name to true,
            Methods.SystemStatus.name to true,
            Methods.SystemPermissions.name to false,
            Methods.SystemRepair.name to false,
            Methods.SystemPolicy.name to false,
            Methods.VpnRestore.name to false,
            Methods.SystemStartActivity.name to false,
            Methods.SystemReboot.name to false,
            Methods.SystemStop.name to false,
            Methods.SystemRestart.name to false,
            Methods.DisplayBaseline.name to false,
            Methods.DisplayTry.name to false,
            Methods.DisplayConfirm.name to false,
            Methods.DisplayCancel.name to false,
            Methods.IflyLogin.name to false,
            Methods.MdmApps.name to false,
            Methods.MdmRowWrite.name to false,
            Methods.MdmRowDelete.name to false,
            Methods.MdmInstall.name to false,
            Methods.MdmUninstall.name to false,
            Methods.MdmReconcile.name to false,
            Methods.SystemdAppListPlan.name to false,
            Methods.SystemdAppListApply.name to false,
            Methods.UpdateInstall.name to false,
            Methods.CompanionRemove.name to false,
            Methods.ManagedProfileDelete.name to false,
            Methods.TasksRecent.name to false,
            Methods.TasksStart.name to false,
            Methods.TasksRemove.name to false,
            Methods.UsageForeground.name to false,
            Methods.ProfileStatus.name to false,
            Methods.ProfileEnsure.name to false,
            Methods.ProfileInstallSelf.name to false,
        )
    }
}
