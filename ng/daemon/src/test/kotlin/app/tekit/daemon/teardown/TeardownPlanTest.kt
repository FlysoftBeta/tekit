package app.tekit.daemon.teardown

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TeardownPlanTest {
    @Test
    fun runsTheSelectedStepsInEnumOrder() {
        val plan = TeardownPlan.of(
            listOf(
                TeardownStep.SYSTEM,
                TeardownStep.UNINSTALL_SELF,
                TeardownStep.UNINSTALL_APPS,
                TeardownStep.MDM_POLICY,
                TeardownStep.MDM_ROWS,
            ),
        )

        assertEquals(
            listOf(
                TeardownStep.UNINSTALL_APPS,
                TeardownStep.MDM_ROWS,
                TeardownStep.MDM_POLICY,
                TeardownStep.SYSTEM,
                TeardownStep.UNINSTALL_SELF,
            ),
            plan.steps,
        )
        assertTrue(plan.selfUninstall)
    }

    @Test
    fun runsEachSelectedStepOnce() {
        val plan = TeardownPlan.of(
            listOf(
                TeardownStep.SYSTEM,
                TeardownStep.SYSTEM,
                TeardownStep.MDM_ROWS,
                TeardownStep.SYSTEM,
            ),
        )

        assertEquals(listOf(TeardownStep.MDM_ROWS, TeardownStep.SYSTEM), plan.steps)
        assertFalse(plan.selfUninstall)
    }

    @Test
    fun anEmptySelectionIsABadRequest() {
        val failure = try {
            TeardownPlan.of(emptyList())
            fail("expected an RpcException")
            error("unreachable")
        } catch (expected: RpcException) {
            expected
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun selfUninstallIsOnlyFlaggedWhenSelected() {
        assertFalse(TeardownPlan.of(listOf(TeardownStep.SYSTEM)).selfUninstall)
        assertTrue(
            TeardownPlan.of(listOf(TeardownStep.UNINSTALL_SELF, TeardownStep.SYSTEM))
                .selfUninstall,
        )
    }

    @Test
    fun uninstallablePackagesAreTrimmedDeduplicatedAndNeverSelf() {
        val packages = TeardownPackages.uninstallable(
            listOf(
                "",
                "   ",
                " com.example.one ",
                Endpoints.APP_PACKAGE,
                "com.example.one",
                "com.example.two",
            ),
        )

        assertEquals(listOf("com.example.one", "com.example.two"), packages)
    }

    @Test
    fun aFailedRunNeverRemovesTekitItself() {
        val plan = TeardownPlan.of(TeardownStep.entries)

        assertNull(TeardownSelfRemoval.of(plan, succeeded = false))
    }

    @Test
    fun aRunWithoutSelfUninstallKeepsTheRowAndWhitelist() {
        val plan = TeardownPlan.of(
            listOf(TeardownStep.MDM_ROWS, TeardownStep.MDM_POLICY, TeardownStep.SYSTEM),
        )

        assertNull(TeardownSelfRemoval.of(plan, succeeded = true))
    }

    @Test
    fun aSuccessfulFullRunRemovesTheRowWhitelistAndTheApp() {
        val removal = TeardownSelfRemoval.of(TeardownPlan.of(TeardownStep.entries), succeeded = true)

        assertEquals(TeardownSelfRemoval(row = true, whitelist = true, uninstallApp = true), removal)
    }

    @Test
    fun selfUninstallWithoutTheMdmStepsLeavesTheRowAndWhitelistAlone() {
        val removal = TeardownSelfRemoval.of(
            TeardownPlan.of(listOf(TeardownStep.SYSTEM, TeardownStep.UNINSTALL_SELF)),
            succeeded = true,
        )

        assertEquals(TeardownSelfRemoval(row = false, whitelist = false, uninstallApp = true), removal)
    }
}
