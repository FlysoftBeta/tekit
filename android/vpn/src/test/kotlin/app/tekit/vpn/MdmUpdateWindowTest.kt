package app.tekit.vpn

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MdmUpdateWindowTest {
    @Before
    fun reset() {
        MdmUpdateWindow.clear()
    }

    @After
    fun cleanUp() {
        MdmUpdateWindow.clear()
    }

    @Test
    fun startsClosed() {
        assertFalse(MdmUpdateWindow.active.value)
    }

    @Test
    fun activateOpensTheWindow() {
        MdmUpdateWindow.activate()
        assertTrue(MdmUpdateWindow.active.value)
    }

    @Test
    fun repeatedActivateKeepsTheWindowOpen() {
        MdmUpdateWindow.activate()
        MdmUpdateWindow.activate()
        assertTrue(MdmUpdateWindow.active.value)
    }

    @Test
    fun clearClosesTheWindowAndIsIdempotent() {
        MdmUpdateWindow.activate()
        MdmUpdateWindow.clear()
        assertFalse(MdmUpdateWindow.active.value)
        MdmUpdateWindow.clear()
        assertFalse(MdmUpdateWindow.active.value)
    }
}
