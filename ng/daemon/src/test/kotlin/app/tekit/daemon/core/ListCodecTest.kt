package app.tekit.daemon.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ListCodecTest {
    @Test
    fun addsWrappedInstallWhitelist() {
        assertEquals(";a;b;", ListCodec.addDelimited(";a;", "b", ';', wrapped = true))
        assertEquals(";a;", ListCodec.addDelimited(null, "a", ';', wrapped = true))
        assertNull(ListCodec.addDelimited(";a;b;", "b", ';', wrapped = true))
    }

    @Test
    fun removesWrappedEntriesAndKeepsEmptyValue() {
        assertEquals(";a;", ListCodec.removeDelimited(";a;b;", listOf("b"), ';', wrapped = true))
        assertEquals("", ListCodec.removeDelimited(";a;", listOf("a"), ';', wrapped = true))
        assertNull(ListCodec.removeDelimited(";a;", listOf("b"), ';', wrapped = true))
    }

    @Test
    fun mergesCommaSeparatedPersistentApps() {
        assertEquals("a,b", ListCodec.merge("a", listOf("a", "b"), ','))
        assertNull(ListCodec.merge("a", listOf("a"), ','))
        assertNull(ListCodec.merge("a,b", listOf("a", "b"), ','))
    }

    @Test
    fun removesCommaSeparatedEntries() {
        assertEquals("a,c", ListCodec.removeDelimited("a,b,c", listOf("b"), ',', wrapped = false))
        assertEquals("", ListCodec.removeDelimited("a", listOf("a"), ',', wrapped = false))
    }
}
