package app.tekit.daemon.ensure

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnsureEngineSelectionTest {
    @Test
    fun aMainTargetSelectsTheTargetEngine() {
        assertEquals(
            "target",
            selectEnsureEngine(Endpoints.USER_ID, "target", "main"),
        )
    }

    @Test
    fun aManagedTargetSelectsTheMainEngine() {
        for (target in listOf(10, 11, Endpoints.MAX_USER_ID)) {
            assertEquals(
                "target $target",
                "main",
                selectEnsureEngine(target, "target", "main"),
            )
        }
    }

    @Test
    fun aMissingSelectedEngineIsNull() {
        assertNull(selectEnsureEngine(10, "target", null))
        assertNull(selectEnsureEngine(Endpoints.USER_ID, null, "main"))
    }
}
