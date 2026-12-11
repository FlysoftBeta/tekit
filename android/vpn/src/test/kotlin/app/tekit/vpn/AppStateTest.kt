package app.tekit.vpn

import app.tekit.protocol.AppConfig
import app.tekit.protocol.LocalPolicyRoutes
import app.tekit.protocol.LogCollectConfig
import app.tekit.protocol.LogKeywordPreset
import app.tekit.protocol.StoredRecord
import app.tekit.protocol.WireJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppStateTest {
    @Test
    fun `config, managed apps and mdm scope round trip through one strict record`() {
        val state = AppState(
            config = AppConfig(
                blockTelemetry = false,
                localPolicy = LocalPolicyRoutes(teaManage = false),
                usbDebugging = true,
                autoActivation = false,
            ),
            managedApps = listOf("com.example.a", "com.example.b"),
            appListBlocklist = listOf("com.example.blocked"),
            mdmScope = listOf("com.example.a", "com.example.b", "com.example.installing"),
            displayBaseDensity = 240,
            installClaims = listOf(InstallClaim("com.example.installing", 12, 1_000)),
        )
        val text = WireJson.json.encodeToString(AppState.serializer(), state)
        assertEquals(state, WireJson.json.decodeFromString(AppState.serializer(), text))
    }

    @Test
    fun `config can be absent while managed apps exist`() {
        val state = AppState(config = null, managedApps = listOf("com.example.a"))
        val text = WireJson.json.encodeToString(AppState.serializer(), state)
        val decoded = WireJson.json.decodeFromString(AppState.serializer(), text)
        assertNull(decoded.config)
        assertEquals(listOf("com.example.a"), decoded.managedApps)
    }

    @Test
    fun `a version 1 record upgrades with an empty blocklist and empty scope`() {
        val original = """{"version":1,"config":null,"managedApps":["com.example.a"]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(1, stored.from)
        assertEquals(original, stored.original)
        assertEquals(AppState(config = null, managedApps = listOf("com.example.a")), stored.value)
    }

    @Test
    fun `a version 2 record upgrades with an empty scope`() {
        val original = """{"version":2,"config":null,"managedApps":["com.example.a"],""" +
            """"appListBlocklist":["com.example.blocked"]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(2, stored.from)
        assertEquals(original, stored.original)
        assertEquals(
            AppState(
                config = null,
                managedApps = listOf("com.example.a"),
                appListBlocklist = listOf("com.example.blocked"),
            ),
            stored.value,
        )
        assertEquals(emptyList<String>(), stored.value.mdmScope)
    }

    @Test
    fun `a version 3 record upgrades with usb debugging off`() {
        val original = """{"version":3,"config":{"catalogs":[],"mocks":{"teaManage":true,""" +
            """"userStrategy":true,"devStrategy":true,"wobSite":true,"appSite":true}},""" +
            """"managedApps":["com.example.a"],"appListBlocklist":[],"mdmScope":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(3, stored.from)
        assertEquals(original, stored.original)
        assertEquals(
            AppState(config = AppConfig(), managedApps = listOf("com.example.a")),
            stored.value,
        )
    }

    @Test
    fun `a version 3 record without a config upgrades unchanged`() {
        val original = """{"version":3,"config":null,"managedApps":[],"appListBlocklist":[],"mdmScope":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(AppState(), stored.value)
    }

    @Test
    fun `a version 4 record upgrades without a display baseline`() {
        val original = """{"version":4,"config":null,"managedApps":["com.example.a"],""" +
            """"appListBlocklist":[],"mdmScope":["com.example.a"]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(4, stored.from)
        assertEquals(
            AppState(managedApps = listOf("com.example.a"), mdmScope = listOf("com.example.a")),
            stored.value,
        )
    }

    @Test
    fun `a version 5 record drops the catalogs and allows auto activation`() {
        val original = """{"version":5,"config":{"catalogs":["http://192.168.1.2:8080/"],"mocks":{"teaManage":false,""" +
            """"userStrategy":true,"devStrategy":true,"wobSite":true,"appSite":true},"usbDebugging":true},""" +
            """"managedApps":[],"appListBlocklist":[],"mdmScope":[],"displayBaseDensity":240}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(5, stored.from)
        assertEquals(
            AppState(
                config = AppConfig(localPolicy = LocalPolicyRoutes(teaManage = false), usbDebugging = true, autoActivation = true),
                displayBaseDensity = 240,
            ),
            stored.value,
        )
    }

    @Test
    fun `a version 6 record upgrades with the process lookup off`() {
        val original = """{"version":6,"config":{"mocks":{"teaManage":true,"userStrategy":true,""" +
            """"devStrategy":true,"wobSite":true,"appSite":true},"usbDebugging":false,"autoActivation":false},""" +
            """"managedApps":[],"appListBlocklist":[],"mdmScope":[],"displayBaseDensity":null}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(6, stored.from)
        assertEquals(AppState(config = AppConfig(autoActivation = false, findProcess = false)), stored.value)
    }

    @Test
    fun `a version 7 record upgrades without install claims`() {
        val original = """{"version":7,"config":null,"managedApps":["com.example.a"],"appListBlocklist":[],""" +
            """"mdmScope":["com.example.a","com.example.b"],"displayBaseDensity":320}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(7, stored.from)
        assertEquals(
            AppState(
                managedApps = listOf("com.example.a"),
                mdmScope = listOf("com.example.a", "com.example.b"),
                displayBaseDensity = 320,
            ),
            stored.value,
        )
    }

    @Test
    fun `a version 8 record upgrades with every new endpoint toggle on`() {
        val original = """{"version":8,"config":{"mocks":{"teaManage":false,"userStrategy":true,""" +
            """"devStrategy":true,"wobSite":true,"appSite":true},"usbDebugging":false,"autoActivation":true,""" +
            """"findProcess":false},"managedApps":[],"appListBlocklist":[],"mdmScope":[],""" +
            """"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(8, stored.from)
        assertEquals(AppState(config = AppConfig(localPolicy = LocalPolicyRoutes(teaManage = false))), stored.value)
    }

    @Test
    fun `a version 9 record maps its endpoint toggles to the semantic switches`() {
        val original = """{"version":9,"config":{"mocks":{"sendMessage":false,"checkCode":false,""" +
            """"insertViolationRecord":false,"uploadViolation":false,"queryApplication":true,"hidingApps":true,""" +
            """"xktptapiHidingApps":true,"xktptapiSmdmHidingApps":true,"teaManage":false,"userStrategy":false,""" +
            """"devStrategy":false,"wobSite":false,"appSite":false,"dcpUpload":true},"usbDebugging":true,""" +
            """"autoActivation":true,"findProcess":false},"managedApps":[],"appListBlocklist":[],"mdmScope":[],""" +
            """"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(9, stored.from)
        val config = AppConfig(
            blockTelemetry = true,
            useLocalPolicy = false,
            localPolicy = LocalPolicyRoutes(false, false, false, false, false),
            usbDebugging = true,
        )
        assertEquals(AppState(config = config), stored.value)
    }

    @Test
    fun `a version 9 record without a config only changes its version`() {
        val original = """{"version":9,"config":null,"managedApps":[],"appListBlocklist":[],"mdmScope":[],""" +
            """"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(AppState(), stored.value)
    }

    @Test
    fun `a version 10 record upgrades with the device capabilities off`() {
        val original = """{"version":10,"config":{"blockTelemetry":true,"useLocalPolicy":true,"usbDebugging":true,""" +
            """"autoActivation":true,"findProcess":false},"managedApps":["com.example.a"],"appListBlocklist":[],""" +
            """"mdmScope":[],"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(10, stored.from)
        assertEquals(
            AppState(config = AppConfig(usbDebugging = true), managedApps = listOf("com.example.a")),
            stored.value,
        )
    }

    @Test
    fun `a version 10 record without a config only changes its version`() {
        val original = """{"version":10,"config":null,"managedApps":[],"appListBlocklist":[],"mdmScope":[],""" +
            """"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(AppState(), stored.value)
    }

    @Test
    fun `a version 11 record upgrades with the log collector off`() {
        val original = """{"version":11,"config":{"blockTelemetry":true,"useLocalPolicy":true,"usbDebugging":true,""" +
            """"allowDocumentsUi":true,"allowStatusBarExpand":false,"allowBluetooth":false,"alwaysRunApps":[],""" +
            """"autoActivation":true,"findProcess":false},"managedApps":[],"appListBlocklist":[],""" +
            """"mdmScope":[],"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(11, stored.from)
        assertEquals(
            AppState(config = AppConfig(usbDebugging = true, allowDocumentsUi = true, logCollect = LogCollectConfig())),
            stored.value,
        )
    }

    @Test
    fun `a version 11 record without a config only changes its version`() {
        val original = """{"version":11,"config":null,"managedApps":[],"appListBlocklist":[],"mdmScope":[],""" +
            """"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(AppState(), stored.value)
    }

    @Test
    fun `a version 12 record drops the status bar switch and adds the log presets off`() {
        val original = """{"version":12,"config":{"blockTelemetry":true,"useLocalPolicy":true,"usbDebugging":true,""" +
            """"allowDocumentsUi":true,"allowStatusBarExpand":true,"allowBluetooth":false,"alwaysRunApps":[],""" +
            """"autoActivation":true,"findProcess":false,"logCollect":{"enabled":true,"bootTrigger":false,""" +
            """"keywords":["boom"],"postTriggerSeconds":30,"retentionDays":7}},"managedApps":[],""" +
            """"appListBlocklist":[],"mdmScope":[],"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(12, stored.from)
        val logCollect = LogCollectConfig(enabled = true, keywords = listOf("boom"), postTriggerSeconds = 30)
        assertEquals(
            AppState(config = AppConfig(usbDebugging = true, allowDocumentsUi = true, logCollect = logCollect)),
            stored.value,
        )
    }

    @Test
    fun `a version 12 record without a config only changes its version`() {
        val original = """{"version":12,"config":null,"managedApps":[],"appListBlocklist":[],"mdmScope":[],""" +
            """"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(AppState(), stored.value)
    }

    @Test
    fun `a version 13 record blocks the VPN consent dialog by default`() {
        val original = """{"version":13,"config":{"blockTelemetry":true,"useLocalPolicy":true,"usbDebugging":true,""" +
            """"allowDocumentsUi":true,"allowBluetooth":false,"alwaysRunApps":[],"autoActivation":true,""" +
            """"findProcess":false,"logCollect":{"enabled":true,"bootTrigger":false,"keywords":["boom"],""" +
            """"presets":["CRASH"],"postTriggerSeconds":30,"retentionDays":7}},"managedApps":[],""" +
            """"appListBlocklist":[],"mdmScope":[],"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(13, stored.from)
        val logCollect = LogCollectConfig(
            enabled = true,
            keywords = listOf("boom"),
            presets = listOf(LogKeywordPreset.CRASH),
            postTriggerSeconds = 30,
        )
        assertEquals(
            AppState(
                config = AppConfig(
                    usbDebugging = true,
                    allowDocumentsUi = true,
                    blockVpnConsent = true,
                    logCollect = logCollect,
                ),
            ),
            stored.value,
        )
    }

    @Test
    fun `a version 13 record without a config only changes its version`() {
        val original = """{"version":13,"config":null,"managedApps":[],"appListBlocklist":[],"mdmScope":[],""" +
            """"displayBaseDensity":null,"installClaims":[]}"""
        val stored = AppState.FORMAT.decode(original)
        stored as StoredRecord.Upgraded
        assertEquals(AppState(), stored.value)
    }

}
