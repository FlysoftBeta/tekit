package app.tekit.daemon.helper

import app.tekit.protocol.MdmAppRow
import org.junit.Assert.assertEquals
import org.junit.Test

class HelperWireRowTest {
    @Test
    fun `a 64-bit app id survives the row encoding`() {
        val row = MdmAppRow(
            appId = 730_902_523_115_737_088L,
            packageName = "com.example",
            versionCode = 3,
            appType = MdmAppRow.APP_TYPE_TEKIT,
        )
        val body = HelperWire.syncBody(SyncParams(emptyList(), emptyList(), listOf(row), null))
        // The deletes and updates counts come first, then the inserts in the row-list layout,
        // then the byte that says there is no ensure row.
        val rows = HelperWire.parseRows(body.copyOfRange(8, body.size - 1))
        assertEquals(listOf(row), rows)
    }
}
