package app.tekit.state

import app.tekit.protocol.DevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class AppStateTest {
    @Test
    fun defaultConfigMapsToDefaultPolicy() {
        val expected =
            DevicePolicy(
                usbDebugging = false,
                allowDocumentsUi = false,
                allowBluetooth = false,
                vpnEnabled = true,
                alwaysRunApps = emptyList(),
            )

        assertEquals(expected, AppConfig().toDevicePolicy(vpnEnabled = true))
    }

    @Test
    fun toDevicePolicyMapsOnlyTheEnforcedFields() {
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
                        postTriggerSeconds = 5,
                        retentionDays = 3,
                    ),
            )

        val expected =
            DevicePolicy(
                usbDebugging = true,
                allowDocumentsUi = true,
                allowBluetooth = true,
                vpnEnabled = false,
                alwaysRunApps = listOf("com.example.one", "com.example.two"),
            )

        assertEquals(expected, config.toDevicePolicy(vpnEnabled = false))
    }
}
