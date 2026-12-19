package app.tekit.state

import app.tekit.protocol.DevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class AppStateTest {
    @Test
    fun defaultStateHasTheSafeSetupIntentAndCurrentVersion() {
        val state = AppState()

        assertEquals(CompanionSetupIntent.DONE, state.companionSetupIntent)
        assertEquals(3, state.version)
    }

    @Test
    fun defaultConfigMapsToDefaultPolicy() {
        val expected =
            DevicePolicy(
                usbDebugging = false,
                allowDocumentsUi = false,
                allowBluetooth = false,
                vpnEnabled = false,
                autoActivation = true,
                alwaysRunApps = emptyList(),
            )

        assertEquals(expected, AppConfig().toDevicePolicy())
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
                vpnEnabled = false,
                autoActivation = false,
                alwaysRunApps = listOf("com.example.one", "com.example.two"),
            )

        assertEquals(expected, config.toDevicePolicy())
    }

    @Test
    fun autoActivationFollowsTheConfig() {
        assertEquals(
            true,
            AppConfig(autoActivation = true).toDevicePolicy().autoActivation,
        )
        assertEquals(
            false,
            AppConfig(autoActivation = false).toDevicePolicy().autoActivation,
        )
    }
}
