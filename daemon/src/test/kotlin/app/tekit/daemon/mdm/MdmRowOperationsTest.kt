package app.tekit.daemon.mdm

import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Test

class MdmRowOperationsTest {
    @Test
    fun aRowWriteRefreshesAfterTheUpsert() {
        val events = mutableListOf<String>()
        val operations = MdmRowOperations(
            upsertRow = { row -> events += "upsert:${row.packageName}" },
            deleteRows = { packageName -> events += "delete:$packageName"; 0 },
            refresh = { events += "refresh" },
        )

        operations.write(row(PACKAGE))

        assertEquals(listOf("upsert:$PACKAGE", "refresh"), events)
    }

    @Test
    fun aRowDeleteRefreshesOnlyWhenARowWasRemoved() {
        val events = mutableListOf<String>()
        var removed = 0
        val operations = MdmRowOperations(
            upsertRow = { events += "upsert" },
            deleteRows = { packageName -> events += "delete:$packageName"; removed },
            refresh = { events += "refresh" },
        )

        assertEquals(0, operations.delete(PACKAGE))
        assertEquals(listOf("delete:$PACKAGE"), events)

        events.clear()
        removed = 1
        assertEquals(1, operations.delete(PACKAGE))
        assertEquals(listOf("delete:$PACKAGE", "refresh"), events)
    }

    private fun row(packageName: String): MdmRow = MdmRow(
        appId = 1L,
        name = "Example",
        packageName = packageName,
        downloadUrl = "https://example.com/app.apk",
        type = 1,
        size = 1_024L,
        versionCode = 7,
        versionName = "7.0",
        signature = "aa:bb:cc",
        md5 = "0123456789abcdef0123456789abcdef",
        rating = 4.5f,
    )

    private companion object {
        const val PACKAGE = "com.example.app"
    }
}
