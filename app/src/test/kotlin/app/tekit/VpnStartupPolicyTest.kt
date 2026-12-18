package app.tekit

import app.tekit.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnStartupPolicyTest {
    private val appPackage = "app.tekit"
    private val otherPackage = "com.example.vpn"
    private val runningForwarder = VpnState.Running("forwarder", "", 0)

    @Test
    fun `starts when always-on selects the app and consent is granted`() {
        assertEquals(
            ForwarderAction.START,
            action(alwaysOn = appPackage, consentPending = false, state = VpnState.Stopped),
        )
    }

    @Test
    fun `does not start while consent is pending`() {
        assertEquals(
            ForwarderAction.NONE,
            action(alwaysOn = appPackage, consentPending = true, state = VpnState.Stopped),
        )
    }

    @Test
    fun `does not start a live service`() {
        assertEquals(
            ForwarderAction.NONE,
            action(alwaysOn = appPackage, consentPending = false, state = VpnState.Starting),
        )
        assertEquals(
            ForwarderAction.NONE,
            action(alwaysOn = appPackage, consentPending = false, state = runningForwarder),
        )
    }

    @Test
    fun `stops a live service when always-on no longer selects the app`() {
        assertEquals(
            ForwarderAction.STOP,
            action(alwaysOn = otherPackage, consentPending = false, state = runningForwarder),
        )
        assertEquals(
            ForwarderAction.STOP,
            action(alwaysOn = otherPackage, consentPending = false, state = VpnState.Starting),
        )
        assertEquals(
            ForwarderAction.STOP,
            action(alwaysOn = null, consentPending = false, state = runningForwarder),
        )
        assertEquals(
            ForwarderAction.STOP,
            action(alwaysOn = otherPackage, consentPending = true, state = runningForwarder),
        )
    }

    @Test
    fun `does nothing when always-on does not select the app and no service is live`() {
        assertEquals(
            ForwarderAction.NONE,
            action(alwaysOn = otherPackage, consentPending = false, state = VpnState.Stopped),
        )
        assertEquals(
            ForwarderAction.NONE,
            action(alwaysOn = null, consentPending = false, state = VpnState.Stopped),
        )
    }

    @Test
    fun `never starts a forwarder without the daemon`() {
        assertEquals(
            ForwarderAction.NONE,
            action(
                alwaysOn = appPackage,
                consentPending = false,
                state = VpnState.Stopped,
                daemonAvailable = false,
            ),
        )
        assertEquals(
            ForwarderAction.NONE,
            action(
                alwaysOn = otherPackage,
                consentPending = false,
                state = VpnState.Stopped,
                daemonAvailable = false,
            ),
        )
    }

    @Test
    fun `stops a live forwarder when the daemon disappears`() {
        assertEquals(
            ForwarderAction.STOP,
            action(
                alwaysOn = appPackage,
                consentPending = false,
                state = runningForwarder,
                daemonAvailable = false,
            ),
        )
        assertEquals(
            ForwarderAction.STOP,
            action(
                alwaysOn = appPackage,
                consentPending = false,
                state = VpnState.Starting,
                daemonAvailable = false,
            ),
        )
        assertEquals(
            ForwarderAction.STOP,
            action(
                alwaysOn = otherPackage,
                consentPending = false,
                state = runningForwarder,
                daemonAvailable = false,
            ),
        )
    }

    @Test
    fun `live states are Running and Starting`() {
        assertTrue(VpnStartupPolicy.isLive(VpnState.Starting))
        assertTrue(VpnStartupPolicy.isLive(runningForwarder))
        assertFalse(VpnStartupPolicy.isLive(VpnState.Stopped))
    }

    private fun action(
        alwaysOn: String?,
        consentPending: Boolean,
        state: VpnState,
        daemonAvailable: Boolean = true,
    ): ForwarderAction =
        VpnStartupPolicy.followForwarder(
            appPackage = appPackage,
            alwaysOnPackage = alwaysOn,
            consentPending = consentPending,
            state = state,
            daemonAvailable = daemonAvailable,
        )
}
