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
        val body = HelperWire.syncBody(
            SyncParams(emptyList(), emptyList(), listOf(row), null, emptyList(), emptyList()),
        )
        // The deletes and updates counts come first (8 bytes), then the inserts in the row-list
        // layout; the trailing 9 bytes are the no-ensure-row byte plus the two empty hide-list counts.
        val rows = HelperWire.parseRows(body.copyOfRange(8, body.size - 9))
        assertEquals(listOf(row), rows)
    }
}
