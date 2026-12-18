package app.tekit.daemon.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListSelfRowTest {
    @Test
    fun anApplyWithNoMainCompanionDoesNotWriteTheSelfRow() {
        var written = false

        AppListSelfRow.assertIfInstalled(mainInstalled = false) { written = true }

        assertFalse(written)
    }

    @Test
    fun anApplyWithAnInstalledMainCompanionReassertsTheSelfRow() {
        var written = false

        AppListSelfRow.assertIfInstalled(mainInstalled = true) { written = true }

        assertTrue(written)
    }
}
