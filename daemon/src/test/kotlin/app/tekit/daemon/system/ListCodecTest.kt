package app.tekit.daemon.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ListCodecTest {
    @Test
    fun addsColonSeparatedComponent() {
        assertEquals(
            "a/a.A:b/b.B",
            ListCodec.add("a/a.A", "b/b.B", ':'),
        )
    }

    @Test
    fun addingAnExistingComponentNeedsNoWrite() {
        assertNull(ListCodec.add("a/a.A:b/b.B", "b/b.B", ':'))
    }

    @Test
    fun addTrimsAndDropsEmptyEntries() {
        assertEquals(
            "a/a.A:b/b.B",
            ListCodec.add(" a/a.A : ", " b/b.B ", ':'),
        )
    }

    @Test
    fun removesOnlyTheRequestedComponent() {
        assertEquals(
            "a/a.A:c/c.C",
            ListCodec.remove("a/a.A:b/b.B:c/c.C", listOf("b/b.B"), ':'),
        )
    }

    @Test
    fun removingAnAbsentComponentNeedsNoWrite() {
        assertNull(ListCodec.remove("a/a.A", listOf("b/b.B"), ':'))
    }

    @Test
    fun removingTheLastEntryWritesAnEmptyValue() {
        assertEquals("", ListCodec.remove("a/a.A", listOf("a/a.A"), ':'))
    }

    @Test
    fun mergesMissingCommaSeparatedApps() {
        assertEquals(
            "one,two,three",
            ListCodec.merge("one", listOf("two", "three", "two"), ','),
        )
    }

    @Test
    fun mergingOnlyPresentAppsNeedsNoWrite() {
        assertNull(ListCodec.merge("one,two", listOf("one", "two"), ','))
    }

    @Test
    fun removesCommaSeparatedAppsWithoutTouchingOthers() {
        assertEquals(
            "one,three",
            ListCodec.remove("one,two,three", listOf("two"), ','),
        )
    }

    @Test
    fun rendersTheInstallWhitelistWrappedInSemicolons() {
        assertEquals(";app.tekit;", ListCodec.add(null, "app.tekit", ';', wrapped = true))
    }

    @Test
    fun mergesIntoAnExistingWrappedWhitelist() {
        assertEquals(
            ";app.tekit;com.example;",
            ListCodec.merge(";app.tekit;", listOf("com.example"), ';', wrapped = true),
        )
    }

    @Test
    fun removingFromTheWhitelistKeepsTheWrapping() {
        assertEquals(";app.tekit;", ListCodec.remove(";app.tekit;com.example;", listOf("com.example"), ';', wrapped = true))
    }

    @Test
    fun removingEveryWhitelistEntryWritesAnEmptyValue() {
        assertEquals("", ListCodec.remove(";app.tekit;", listOf("app.tekit"), ';', wrapped = true))
    }

    @Test
    fun removingFromAnUnsetListNeedsNoWrite() {
        assertNull(ListCodec.remove(null, listOf("app.tekit"), ';', wrapped = true))
    }

    @Test
    fun valuesDropsEmptyEntries() {
        assertEquals(listOf("one", "two"), ListCodec.values(",one,,two,", ','))
        assertEquals(emptyList<String>(), ListCodec.values(null, ','))
    }
}
