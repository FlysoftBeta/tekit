package app.tekit.state

import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.DevicePolicyUpdate
import org.junit.Assert.assertEquals
import org.junit.Test

class AppStateTest {
    @Test
    fun devicePolicyCarriesManagedScopeAndFiltersItsPersistentChoices() {
        val config = AppConfig(alwaysRunApps = listOf(" com.example.kept ", "com.example.removed"))
        val managed = listOf("com.example.kept", "com.example.disabled")
        val update = config.toDevicePolicyUpdate(managed)

        assertEquals(managed, update.managedApps)
        assertEquals(listOf("com.example.kept"), update.policy.alwaysRunApps)
        assertEquals(emptyList<String>(), config.toDevicePolicyUpdate(emptyList()).policy.alwaysRunApps)
    }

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

        val config = AppStateCodec.decode("""{"version":5,"config":{}}""").config
        assertEquals(DevicePolicyUpdate(expected, autoStopOemComponents = true), config.toDevicePolicyUpdate())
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
                autoStopOemComponents = false,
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
                vpnEnabled = true,
                alwaysRunApps = listOf("com.example.one", "com.example.two"),
            )

        val state = AppState(config = config)
        val saved = AppStateCodec.decode(AppStateCodec.encode(state))
        assertEquals(DevicePolicyUpdate(expected, autoStopOemComponents = false), saved.config.toDevicePolicyUpdate())
    }
}
