package app.tekit.daemon.companion

import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSetupPostInstallTest {
    @Test
    fun everyRequiredGateSatisfiedLeavesNoProblems() {
        val problems = postInstallProblems(
            vpnEnabled = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete(),
        )

        assertTrue(problems.isEmpty())
    }

    @Test
    fun theMainCompanionMustBeInstalledAtTheExpectedVersion() {
        val missing = postInstallProblems(
            vpnEnabled = false,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(installedVersion = null),
        )
        val outdated = postInstallProblems(
            vpnEnabled = false,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(installedVersion = EXPECTED_VERSION - 1),
        )

        assertEquals(
            listOf("${Endpoints.APP_PACKAGE} is not installed"),
            missing,
        )
        assertEquals(
            listOf(
                "${Endpoints.APP_PACKAGE} is version " +
                    "${EXPECTED_VERSION - 1}, expected $EXPECTED_VERSION",
            ),
            outdated,
        )
    }

    @Test
    fun accessibilityAndAssistantAreAlwaysRequired() {
        val problems = postInstallProblems(
            vpnEnabled = false,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(
                snapshot = completeSnapshot(accessibility = false),
                assistant = "com.example.other/.Assistant",
            ),
        )

        assertEquals(
            listOf(
                "the accessibility service is not enabled",
                "the main user's assistant is com.example.other/.Assistant, " +
                    "expected ${EnsureTargets.ASSISTANT_COMPONENT}",
            ),
            problems,
        )
    }

    @Test
    fun aVpnEnabledPolicyRequiresEveryVpnGate() {
        val problems = postInstallProblems(
            vpnEnabled = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(
                snapshot = completeSnapshot(vpnAppOp = false, alwaysOnVpn = false, lockdown = false),
                confirmDialogDisabled = false,
                mdmserviceVpnIgnored = false,
            ),
        )

        assertEquals(
            listOf(
                "${Endpoints.APP_PACKAGE}'s activate_vpn app op is not allowed",
                "the always-on VPN is not ${Endpoints.APP_PACKAGE}",
                "the always-on VPN lockdown is not 1",
                "the VPN confirmation dialog is not disabled",
                "${Endpoints.MDM_SERVICE_PACKAGE}'s activate_vpn app op is not ignored",
            ),
            problems,
        )
    }

    @Test
    fun aVpnDisabledPolicyDoesNotRequireTheVpnGates() {
        val problems = postInstallProblems(
            vpnEnabled = false,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(
                snapshot = completeSnapshot(vpnAppOp = false, alwaysOnVpn = false, lockdown = false),
                confirmDialogDisabled = false,
                mdmserviceVpnIgnored = false,
            ),
        )

        assertTrue(problems.isEmpty())
    }

    @Test
    fun anAbsentMdmserviceIsNotRequiredAndNoDialogPackageMeansNoDialog() {
        val problems = postInstallProblems(
            vpnEnabled = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(
                confirmDialogDisabled = true,
                mdmserviceVpnIgnored = null,
            ),
        )

        assertTrue(problems.isEmpty())
    }

    @Test
    fun theReadBackRetriesUntilAnAsynchronousWriteIsVisible() {
        val sequence = listOf(complete().copy(assistant = null), complete())
        val sleeps = mutableListOf<Long>()
        var reads = 0

        val problems = awaitPostInstallProblems(
            timeoutMs = 1_000,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                sequence[reads - 1]
            },
            problems = { postInstallProblems(true, EXPECTED_VERSION, it) },
        )

        assertTrue(problems.isEmpty())
        assertEquals(2, reads)
        assertEquals(listOf(200L), sleeps)
    }

    @Test
    fun theReadBackStaysBoundedWhenTheGateNeverAppears() {
        val sleeps = mutableListOf<Long>()
        var reads = 0

        val problems = awaitPostInstallProblems(
            timeoutMs = 600,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                complete().copy(assistant = null)
            },
            problems = { postInstallProblems(false, EXPECTED_VERSION, it) },
        )

        assertEquals(1, problems.size)
        assertTrue(problems.single().startsWith("the main user's assistant is unset"))
        // 600ms / 200ms poll: the first read plus three bounded retries.
        assertEquals(4, reads)
        assertEquals(listOf(200L, 200L, 200L), sleeps)
    }

    @Test
    fun aSatisfiedReadBackDoesNotWait() {
        var reads = 0
        val sleeps = mutableListOf<Long>()

        val problems = awaitPostInstallProblems(
            timeoutMs = 1_000,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                complete()
            },
            problems = { postInstallProblems(true, EXPECTED_VERSION, it) },
        )

        assertTrue(problems.isEmpty())
        assertEquals(1, reads)
        assertTrue(sleeps.isEmpty())
    }

    private fun complete(): PostInstallReadings = PostInstallReadings(
        installedVersion = EXPECTED_VERSION,
        snapshot = completeSnapshot(),
        assistant = EnsureTargets.ASSISTANT_COMPONENT,
        confirmDialogDisabled = true,
        mdmserviceVpnIgnored = true,
    )

    private fun completeSnapshot(
        accessibility: Boolean = true,
        vpnAppOp: Boolean = true,
        alwaysOnVpn: Boolean = true,
        lockdown: Boolean = true,
    ): PermissionSnapshot = PermissionSnapshot(
        accessibility = accessibility,
        vpnAppOp = vpnAppOp,
        alwaysOnVpn = alwaysOnVpn,
        lockdown = lockdown,
    )

    private companion object {
        const val EXPECTED_VERSION = 42
    }
}
