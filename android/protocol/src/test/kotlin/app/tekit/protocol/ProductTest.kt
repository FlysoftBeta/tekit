package app.tekit.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductTest {
    private fun appConfig(): JsonObject = buildJsonObject {
        put("localPolicy", buildJsonObject { put("teaManage", false) })
        put("autoActivation", false)
    }

    private fun deployRecord(): DeployRecord = DeployRecord(
        deployId = "run-1",
        deploy = DeployInput(appConfig(), ReleaseManifest(32, "0.16.16", "aa", "bb")),
        status = DeployStatus(DeployPhase.STARTING, "installer deployed", 7),
    )

    @Test
    fun `deploy record round trips through the strict wire json`() {
        val record = deployRecord()
        val text = WireJson.json.encodeToString(DeployRecord.serializer(), record)
        assertEquals(record, WireJson.json.decodeFromString(DeployRecord.serializer(), text))
    }

    @Test
    fun `unknown fields are rejected`() {
        val text = WireJson.json.encodeToString(DeployRecord.serializer(), deployRecord())
        val withUnknown = text.replaceFirst("{", "{\"unexpected\":1,")
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(DeployRecord.serializer(), withUnknown)
        }
    }

    @Test
    fun `deploy input is optional and status is required`() {
        val completed = """{"version":4,"deployId":"a","deploy":null,"status":{"phase":"complete","detail":null,"updatedAt":1}}"""
        assertEquals(DeployPhase.COMPLETE, WireJson.json.decodeFromString(DeployRecord.serializer(), completed).status.phase)
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(DeployRecord.serializer(), """{"version":4,"deployId":"a","deploy":null}""")
        }
    }

    @Test
    fun `app config without optional fields decodes with their defaults`() {
        val text = """{"localPolicy":{"teaManage":true,"userStrategy":true,""" +
            """"devStrategy":true,"wobSite":true,"appSite":true}}"""
        assertEquals(AppConfig(), WireJson.json.decodeFromString(AppConfig.serializer(), text))
    }

    @Test
    fun `the deploy input carries the app config without reading it`() {
        // A seed for another App version, with a field this build does not know, passes through.
        val seed = """{"version":4,"deployId":"a","deploy":{"appConfig":{"futureSetting":[1,2]},""" +
            """"release":null},"status":{"phase":"starting","detail":null,"updatedAt":1}}"""
        val record = WireJson.json.decodeFromString(DeployRecord.serializer(), seed)
        assertEquals("[1,2]", record.deploy?.appConfig?.get("futureSetting").toString())
    }

    @Test
    fun `local policy routes cover exactly the local policy endpoints`() {
        val policy = MockEndpoint.entries.filter { it.group == MockGroup.LOCAL_POLICY }
        assertEquals(5, policy.size)
        for (endpoint in policy) {
            assertTrue(endpoint.name, LocalPolicyRoutes().enabled(endpoint))
        }
        assertFalse(LocalPolicyRoutes(teaManage = false).enabled(MockEndpoint.TEA_MANAGE))
        assertTrue(LocalPolicyRoutes(teaManage = false).enabled(MockEndpoint.APP_SITE))
    }

    @Test
    fun `deploy record version 1 drops the catalogs of its seed`() {
        val v1 = """{"version":1,"deploy":{"appConfig":{"catalogs":["http://c/"],"mocks":{"teaManage":false,""" +
            """"userStrategy":true,"devStrategy":true,"wobSite":true,"appSite":true},"usbDebugging":true}},""" +
            """"status":{"phase":"starting","detail":null,"updatedAt":1}}"""
        val stored = DeployRecord.FORMAT.decode(v1) as StoredRecord.Upgraded
        assertEquals(1, stored.from)
        assertEquals(
            """{"mocks":{"teaManage":false,"userStrategy":true,"devStrategy":true,"wobSite":true,""" +
                """"appSite":true},"usbDebugging":true}""",
            stored.value.deploy?.appConfig.toString(),
        )
    }

    @Test
    fun `completed deploy record version 1 upgrades without a seed`() {
        val v1 = """{"version":1,"deploy":null,"status":{"phase":"complete","detail":null,"updatedAt":1}}"""
        val stored = DeployRecord.FORMAT.decode(v1) as StoredRecord.Upgraded
        assertEquals(null, stored.value.deploy)
    }

    @Test
    fun `deploy record version 2 upgrades to the booting phase format unchanged`() {
        val v2 = """{"version":2,"deploy":{"appConfig":{}},""" +
            """"status":{"phase":"launching","detail":null,"updatedAt":5}}"""
        val stored = DeployRecord.FORMAT.decode(v2) as StoredRecord.Upgraded
        assertEquals(2, stored.from)
        assertEquals(DeployRecord.VERSION, stored.value.version)
        assertEquals(DeployInput(JsonObject(emptyMap()), release = null), stored.value.deploy)
        assertEquals(DeployStatus(DeployPhase.LAUNCHING, null, 5), stored.value.status)
    }

    @Test
    fun `deploy record requires its id and the release of its input`() {
        val withoutId = """{"version":4,"deploy":null,"status":{"phase":"complete","detail":null,"updatedAt":1}}"""
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(DeployRecord.serializer(), withoutId)
        }
        val withoutRelease = """{"version":4,"deployId":"a","deploy":{"appConfig":{}},""" +
            """"status":{"phase":"starting","detail":null,"updatedAt":1}}"""
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(DeployRecord.serializer(), withoutRelease)
        }
    }

    @Test
    fun `deploy record version 3 gets the upgraded id and a release-less input`() {
        val v3 = """{"version":3,"deploy":{"appConfig":{}},""" +
            """"status":{"phase":"app_installed","detail":null,"updatedAt":9}}"""
        val stored = DeployRecord.FORMAT.decode(v3) as StoredRecord.Upgraded
        assertEquals(3, stored.from)
        assertEquals(v3, stored.original)
        assertEquals(
            DeployRecord(
                deployId = DeployRecord.UPGRADED_DEPLOY_ID,
                deploy = DeployInput(JsonObject(emptyMap()), release = null),
                status = DeployStatus(DeployPhase.APP_INSTALLED, null, 9),
            ),
            stored.value,
        )
    }

    @Test
    fun `completed deploy record version 3 upgrades without an input`() {
        val v3 = """{"version":3,"deploy":null,"status":{"phase":"complete","detail":null,"updatedAt":2}}"""
        val stored = DeployRecord.FORMAT.decode(v3) as StoredRecord.Upgraded
        assertEquals(DeployRecord.UPGRADED_DEPLOY_ID, stored.value.deployId)
        assertEquals(null, stored.value.deploy)
    }

    @Test
    fun `download url is built from the compiled prefix`() {
        assertEquals("https://api.changyan.com/tekit/apk/0123.apk", Endpoints.downloadUrl("0123"))
    }

    @Test
    fun `update record keeps its envelope version`() {
        val status = UpdateStatus(UpdatePhase.IDLE, null, 0, "", 1)
        val record = UpdateRecord(status = status)
        val text = WireJson.json.encodeToString(UpdateRecord.serializer(), record)
        assertEquals(record, WireJson.json.decodeFromString(UpdateRecord.serializer(), text))
    }

    @Test
    fun `permission snapshot is only satisfied when everything is true`() {
        assertFalse(PermissionSnapshot(accessibility = true, activateVpn = true, alwaysOnVpn = true, lockdown = false).satisfied)
        assertTrue(PermissionSnapshot(accessibility = true, activateVpn = true, alwaysOnVpn = true, lockdown = true).satisfied)
    }

    @Test
    fun `only name and versionCode make an app-list change`() {
        val left = MdmAppRow.fromMdmApp(
            MdmApp(5, "app", "com.example", "https://x/1.apk", 2, "1.0", 10, 4, "aa", "bb"),
        )
        val drift = left.copy(appId = 9, iconUrl = "icon", downloadUrl = "other", rating = 1.5, md5 = "cc")
        assertTrue(MdmAppRow.listChanges(left, drift).isEmpty())
        assertEquals(
            listOf(
                AppListFieldChange(AppListField.NAME, "app", "other"),
                AppListFieldChange(AppListField.VERSION_CODE, "2", "3"),
            ),
            MdmAppRow.listChanges(left, left.copy(name = "other", versionCode = 3)),
        )
    }

    @Test
    fun `bootstrap status phases are stable on the wire`() {
        val decoder = Json { ignoreUnknownKeys = false }
        assertEquals(
            DeployPhase.LAUNCHING,
            decoder.decodeFromString(DeployStatus.serializer(), """{"phase":"launching","detail":null,"updatedAt":1}""").phase,
        )
    }
}
