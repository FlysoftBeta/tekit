package app.tekit.daemon.ensure

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.VpnRestoreFailure
import app.tekit.protocol.VpnRestoreStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionSnapshotReadingTest {
    private val component = Endpoints.ACCESSIBILITY_COMPONENT

    @Test
    fun mapsAllFourGates() {
        val snapshot = permissionSnapshot(
            accessibilityServices = component,
            accessibilityEnabled = "1",
            vpnAppOp = true,
            alwaysOnVpnApp = "app.tekit",
            alwaysOnVpnLockdown = "1",
        )

        assertTrue(snapshot.accessibility)
        assertTrue(snapshot.vpnAppOp)
        assertTrue(snapshot.alwaysOnVpn)
        assertTrue(snapshot.lockdown)
    }

    @Test
    fun accessibilityNeedsBothTheComponentAndTheFlag() {
        val componentOnly = permissionSnapshot(
            accessibilityServices = component,
            accessibilityEnabled = "0",
            vpnAppOp = false,
            alwaysOnVpnApp = null,
            alwaysOnVpnLockdown = null,
        )
        val flagOnly = permissionSnapshot(
            accessibilityServices = null,
            accessibilityEnabled = "1",
            vpnAppOp = false,
            alwaysOnVpnApp = null,
            alwaysOnVpnLockdown = null,
        )

        assertFalse(componentOnly.accessibility)
        assertFalse(flagOnly.accessibility)
    }

    @Test
    fun accessibilityKeepsOtherComponentsAndToleratesSpaces() {
        val snapshot = permissionSnapshot(
            accessibilityServices = "com.example.other/com.example.Service : $component",
            accessibilityEnabled = "1",
            vpnAppOp = false,
            alwaysOnVpnApp = null,
            alwaysOnVpnLockdown = null,
        )

        assertTrue(snapshot.accessibility)
    }

    @Test
    fun alwaysOnVpnMustBeTheAppPackage() {
        val other = permissionSnapshot(
            accessibilityServices = null,
            accessibilityEnabled = null,
            vpnAppOp = false,
            alwaysOnVpnApp = "com.example.vpn",
            alwaysOnVpnLockdown = "1",
        )

        assertFalse(other.alwaysOnVpn)
        assertTrue(other.lockdown)
    }

    @Test
    fun lockdownMustBeExactlyOne() {
        val spelledOut = permissionSnapshot(
            accessibilityServices = null,
            accessibilityEnabled = null,
            vpnAppOp = false,
            alwaysOnVpnApp = "app.tekit",
            alwaysOnVpnLockdown = "true",
        )

        assertFalse(spelledOut.lockdown)
    }

    @Test
    fun theVpnAppOpIsReportedAsRead() {
        val snapshot = permissionSnapshot(
            accessibilityServices = null,
            accessibilityEnabled = null,
            vpnAppOp = false,
            alwaysOnVpnApp = null,
            alwaysOnVpnLockdown = null,
        )

        assertFalse(snapshot.vpnAppOp)
    }

    @Test
    fun defaultsToTheEnabledPolicyWithoutRestoreFailures() {
        val snapshot = permissionSnapshot(
            accessibilityServices = null,
            accessibilityEnabled = null,
            vpnAppOp = false,
            alwaysOnVpnApp = null,
            alwaysOnVpnLockdown = null,
        )

        assertTrue(snapshot.vpnEnabled)
        assertTrue(snapshot.vpnRestoreFailures.isEmpty())
    }

    @Test
    fun carriesThePolicyStateAndTheRestoreFailures() {
        val failure = VpnRestoreFailure(
            VpnRestoreStep.APP_OPS,
            RpcError(ErrorCode.PERMISSION_DENIED, "the AppOp write was refused"),
        )

        val snapshot = permissionSnapshot(
            accessibilityServices = null,
            accessibilityEnabled = null,
            vpnAppOp = false,
            alwaysOnVpnApp = null,
            alwaysOnVpnLockdown = null,
            vpnEnabled = false,
            vpnRestoreFailures = listOf(failure),
        )

        assertFalse(snapshot.vpnEnabled)
        assertEquals(listOf(failure), snapshot.vpnRestoreFailures)
    }
}
