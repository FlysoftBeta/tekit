package app.tekit.state

import app.tekit.protocol.DevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateTest {
    @Test
    fun defaultStateHasTheSafeSetupIntentAndCurrentVersion() {
        val state = AppState()

        assertEquals(CompanionSetupIntent.DONE, state.companionSetupIntent)
        assertFalse(state.companionInstalled)
        assertEquals(DockOpenMode.OFF, state.dockOpenMode)
        assertEquals(3, state.version)
    }

    @Test
    fun recordsWithoutDockAndCompanionFieldsUseDefaultValues() {
        val state = AppStateCodec.decode("""{"version":3,"config":{"autoActivation":true},"vpnWanted":true}""")

        assertFalse(state.companionInstalled)
        assertEquals(DockOpenMode.OFF, state.dockOpenMode)
    }

    @Test
    fun defaultStateMapsToDefaultPolicy() {
        val expected =
            DevicePolicy(
                usbDebugging = false,
                allowDocumentsUi = false,
                allowBluetooth = false,
                autoActivation = true,
                alwaysRunApps = emptyList(),
            )

        assertEquals(expected, AppState().toDevicePolicy())
    }

    @Test
    fun toDevicePolicyMapsTheDaemonFields() {
        val config =
            AppConfig(
                blockTelemetry = false,
                useLocalPolicy = false,
                localPolicy =
                    LocalPolicyConfig(
                        teaManage = false,
                        userStrategy = false,
                        devStrategy = false,
                        wobSite = false,
                        appSite = false,
                    ),
                usbDebugging = true,
                allowDocumentsUi = true,
                allowBluetooth = true,
                alwaysRunApps = listOf("com.example.one", "com.example.two"),
                autoActivation = false,
                findProcess = true,
                logCollect =
                    LogCollectConfig(
                        enabled = true,
                        bootTrigger = true,
                        keywords = listOf("keyword"),
                        presets = listOf("preset"),
                        bufferMegabytes = 16,
                    ),
            )

        val expected =
            DevicePolicy(
                usbDebugging = true,
                allowDocumentsUi = true,
                allowBluetooth = true,
                autoActivation = false,
                alwaysRunApps = listOf("com.example.one", "com.example.two"),
            )

        assertEquals(expected, AppState(config = config).toDevicePolicy())
    }

    @Test
    fun autoActivationFollowsTheConfig() {
        assertEquals(
            true,
            AppState(config = AppConfig(autoActivation = true)).toDevicePolicy().autoActivation,
        )
        assertEquals(
            false,
            AppState(config = AppConfig(autoActivation = false)).toDevicePolicy().autoActivation,
        )
    }

    @Test
    fun dockAssistantRequiresHomeModeAndConfirmedCompanion() {
        val state = AppState(dockOpenMode = DockOpenMode.HOME)
        assertFalse(state.toDevicePolicy().dockAssistant)

        val installed = state.copy(companionInstalled = true)
        assertTrue(installed.toDevicePolicy().dockAssistant)
        for (mode in listOf(DockOpenMode.OFF, DockOpenMode.OVERLAY)) {
            assertFalse(installed.copy(dockOpenMode = mode).toDevicePolicy().dockAssistant)
        }
    }
}
