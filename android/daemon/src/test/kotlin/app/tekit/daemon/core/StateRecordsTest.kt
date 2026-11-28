package app.tekit.daemon.core

import app.tekit.protocol.DeployInput
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DeployRecord
import app.tekit.protocol.DeployStatus
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateRecord
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.WireJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class StateRecordsTest {
    private fun deployRecord(): DeployRecord = DeployRecord(
        deploy = DeployInput(),
        status = DeployStatus(DeployPhase.LAUNCHING, "tekadbd injected", 11),
    )

    @Test
    fun `deploy record round trips strictly`() {
        val record = deployRecord()
        val text = StateRecords.encodeDeploy(record)
        assertEquals(record, StateRecords.decodeDeploy(text))
    }

    @Test
    fun `unknown deploy fields are rejected`() {
        val text = StateRecords.encodeDeploy(deployRecord()).replaceFirst("{", "{\"unexpected\":1,")
        assertThrows(RpcException::class.java) { StateRecords.decodeDeploy(text) }
    }

    @Test
    fun `legacy bootstrap and state merge into a deploy record`() {
        val bootstrap = """
            {"version":3,"selfApp":{"appId":1},"appConfig":{"catalogs":["https://catalog.example"]}}
        """.trimIndent()
        val state = """
            {"phase":"app_installed","detail":"waiting for the App","updatedAt":42}
        """.trimIndent()
        val record = StateRecords.synthesizeLegacyDeploy(bootstrap, state)
        assertEquals(DeployPhase.STARTING, record.status.phase)
        assertEquals("waiting for the App", record.status.detail)
        assertEquals(42, record.status.updatedAt)
        assertEquals(listOf("https://catalog.example"), record.deploy?.appConfig?.catalogs)
    }

    @Test
    fun `legacy complete and failed phases are preserved`() {
        val complete = StateRecords.synthesizeLegacyDeploy(
            null,
            """{"phase":"complete","detail":null,"updatedAt":7}""",
        )
        assertEquals(DeployPhase.COMPLETE, complete.status.phase)
        assertNull(complete.deploy)

        val failed = StateRecords.synthesizeLegacyDeploy(
            null,
            """{"phase":"failed","detail":"no network","updatedAt":8}""",
        )
        assertEquals(DeployPhase.FAILED, failed.status.phase)
    }

    @Test
    fun `a bare legacy update status is wrapped into a record`() {
        val status = UpdateStatus(UpdatePhase.RESTARTING, null, 16, "0.16", 99)
        val text = WireJson.json.encodeToString(UpdateStatus.serializer(), status)
        val record = StateRecords.wrapLegacyUpdate(text)
        assertEquals(UpdateRecord.VERSION, record.version)
        assertEquals(status, record.status)
    }

    @Test
    fun `a corrupt legacy update status is rejected`() {
        assertThrows(RpcException::class.java) { StateRecords.wrapLegacyUpdate("""{"phase":"nope"}""") }
    }
}
