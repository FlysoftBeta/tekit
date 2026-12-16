package app.tekit.daemon

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainScopedMethodsTest {
    @Test
    fun classifiesEveryMethodOfTheTable() {
        for ((method, mainScoped) in expected) {
            assertEquals(method, mainScoped, MainScopedMethods.requiresMainTarget(method))
        }
    }

    @Test
    fun mainTargetAllowsEveryMethod() {
        for (method in expected.keys) {
            assertTrue(method, MainScopedMethods.allows(method, Endpoints.USER_ID))
        }
    }

    @Test
    fun nonMainTargetAllowsOnlyMethodsOutsideTheRule() {
        for (target in listOf(10, 11, Endpoints.MAX_USER_ID)) {
            for ((method, mainScoped) in expected) {
                assertEquals(
                    "$method for target $target",
                    !mainScoped,
                    MainScopedMethods.allows(method, target),
                )
            }
        }
    }

    @Test
    fun unknownMethodKeepsItsOwnSemantics() {
        assertFalse(MainScopedMethods.requiresMainTarget("unknown.method"))
        assertTrue(MainScopedMethods.allows("unknown.method", 10))
    }

    @Test
    fun refusalIsNullForTheMainTarget() {
        assertNull(MainScopedMethods.refusal(Methods.SystemPolicy.name, Endpoints.USER_ID))
    }

    @Test
    fun refusalNamesTheOperationAndTarget() {
        val refusal = MainScopedMethods.refusal(Methods.SystemPolicy.name, 10)
        assertEquals(ErrorCode.PERMISSION_DENIED, refusal?.code)
        assertTrue(refusal?.message.orEmpty().contains(Methods.SystemPolicy.name))
        assertTrue(refusal?.message.orEmpty().contains("target is 10"))
    }

    @Test
    fun refusalKeepsTheCallerDetail() {
        val detail = "updating both the main and the Managed App instances is not implemented"
        val refusal = MainScopedMethods.refusal(Methods.UpdateInstall.name, 10, detail)
        assertTrue(refusal?.message.orEmpty().contains(detail))
    }

    private companion object {
        val expected = mapOf(
            Methods.SystemHello.name to false,
            Methods.SystemStatus.name to false,
            Methods.SystemPermissions.name to true,
            Methods.SystemRepair.name to true,
            Methods.SystemPolicy.name to true,
            Methods.VpnRestore.name to true,
            Methods.SystemStartActivity.name to false,
            Methods.SystemReboot.name to false,
            Methods.SystemStop.name to false,
            Methods.SystemRestart.name to false,
            Methods.DisplayBaseline.name to true,
            Methods.DisplayTry.name to true,
            Methods.DisplayConfirm.name to true,
            Methods.DisplayCancel.name to true,
            Methods.IflyLogin.name to false,
            Methods.MdmApps.name to false,
            Methods.MdmRowWrite.name to false,
            Methods.MdmRowDelete.name to false,
            Methods.MdmInstall.name to false,
            Methods.MdmUninstall.name to false,
            Methods.MdmReconcile.name to false,
            Methods.SystemdAppListPlan.name to false,
            Methods.SystemdAppListApply.name to false,
            Methods.UpdateInstall.name to true,
            Methods.Teardown.name to true,
            Methods.TasksRecent.name to false,
            Methods.TasksStart.name to false,
            Methods.TasksRemove.name to false,
            Methods.UsageForeground.name to false,
            Methods.ProfileStatus.name to false,
            Methods.ProfileEnsure.name to false,
            Methods.ProfileInstallSelf.name to false,
            Methods.ProfileActivate.name to false,
        )
    }
}
