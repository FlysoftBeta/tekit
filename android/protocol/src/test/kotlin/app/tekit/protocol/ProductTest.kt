package app.tekit.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductTest {
    private fun appConfig(): AppConfig = AppConfig(
        catalogs = listOf("https://catalog.example/api/v1/manifest"),
        download = DownloadConfig("https", "api.changyan.com", "/tekit/apk/"),
        mitm = MitmConfig(listOf(MitmCert("*.changyan.com", "pem"))),
        mocks = MockToggles(teaManage = true, userStrategy = false),
    )

    private fun deployRecord(): DeployRecord = DeployRecord(
        deploy = DeployInput(appConfig()),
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
        val completed = """{"version":1,"deploy":null,"status":{"phase":"complete","detail":null,"updatedAt":1}}"""
        assertEquals(DeployPhase.COMPLETE, WireJson.json.decodeFromString(DeployRecord.serializer(), completed).status.phase)
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(DeployRecord.serializer(), """{"version":1,"deploy":null}""")
        }
    }

    @Test
    fun `download url is built from the configured prefix`() {
        val download = DownloadConfig("https", "api.changyan.com", "/tekit/apk/")
        assertEquals("https://api.changyan.com/tekit/apk/0123.apk", download.url("0123"))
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
    fun `mdm rows compare by value without hidden identity`() {
        val left = MdmAppRow.fromMdmApp(
            MdmApp(5, "app", "com.example", "https://x/1.apk", 2, "1.0", 10, 4, "aa", "bb"),
            showHiding = 0,
        )
        val right = left.copy(name = "other")
        assertTrue(MdmAppRow.sameValues(left, left.copy()))
        assertFalse(MdmAppRow.sameValues(left, right))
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
