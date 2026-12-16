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
    fun vpnRestoreIsAllowedForEveryTarget() {
        assertFalse(MainScopedMethods.requiresMainTarget(Methods.VpnRestore.name))
        assertTrue(MainScopedMethods.allows(Methods.VpnRestore.name, Endpoints.USER_ID))
        for (target in listOf(10, 11, Endpoints.MAX_USER_ID)) {
            assertTrue("target $target", MainScopedMethods.allows(Methods.VpnRestore.name, target))
        }
    }

    @Test
    fun displayMethodsHaveNoMainTargetRule() {
        val displayMethods = listOf(
            Methods.DisplayBaseline.name,
            Methods.DisplayTry.name,
            Methods.DisplayConfirm.name,
            Methods.DisplayCancel.name,
        )
        for (method in displayMethods) {
            assertFalse(method, MainScopedMethods.requiresMainTarget(method))
            for (target in listOf(Endpoints.USER_ID, 10, 11, Endpoints.MAX_USER_ID)) {
                assertTrue("$method for target $target", MainScopedMethods.allows(method, target))
            }
        }
    }

    @Test
    fun updateInstallRefusesNonMainTargets() {
        val method = Methods.UpdateInstall.name
        assertTrue(method, MainScopedMethods.requiresMainTarget(method))
        assertNull(method, MainScopedMethods.refusal(method, Endpoints.USER_ID))
        for (target in listOf(10, 11, Endpoints.MAX_USER_ID)) {
            val refusal = MainScopedMethods.refusal(method, target)
            assertEquals(method, ErrorCode.PERMISSION_DENIED, refusal?.code)
            assertTrue("$method for target $target", refusal?.message.orEmpty().contains("target is $target"))
        }
    }

    @Test
    fun companionRemoveAndManagedProfileDeleteHaveNoMainTargetRule() {
        for (method in listOf(Methods.CompanionRemove.name, Methods.ManagedProfileDelete.name)) {
            assertFalse(method, MainScopedMethods.requiresMainTarget(method))
            for (target in listOf(Endpoints.USER_ID, 10, 11, Endpoints.MAX_USER_ID)) {
                assertTrue("$method for target $target", MainScopedMethods.allows(method, target))
            }
        }
    }

    @Test
    fun refusalIsNullForTheMainTarget() {
        assertNull(MainScopedMethods.refusal(Methods.UpdateInstall.name, Endpoints.USER_ID))
    }

    @Test
    fun refusalNamesTheOperationAndTarget() {
        val refusal = MainScopedMethods.refusal(Methods.UpdateInstall.name, 10)
        assertEquals(ErrorCode.PERMISSION_DENIED, refusal?.code)
        assertTrue(refusal?.message.orEmpty().contains(Methods.UpdateInstall.name))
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
            Methods.UpdateInstall.name to true,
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
