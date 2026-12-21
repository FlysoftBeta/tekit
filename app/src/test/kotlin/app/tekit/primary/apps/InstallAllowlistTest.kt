package app.tekit.primary.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InstallAllowlistTest {
    @Test
    fun appendsToAnExistingWrappedList() {
        assertEquals(";com.example.one;com.example.two;", allowlistWithPackage(";com.example.one;", "com.example.two"))
    }

    @Test
    fun keepsTheStoredValueWhenThePackageIsAlreadyListed() {
        assertNull(allowlistWithPackage(";com.example.one;com.example.two;", "com.example.two"))
    }

    @Test
    fun rendersTheFirstEntryAsAWrappedList() {
        assertEquals(";com.example.one;", allowlistWithPackage(null, "com.example.one"))
        assertEquals(";com.example.one;", allowlistWithPackage("", "com.example.one"))
    }

    @Test
    fun trimsEntriesAndDropsEmptyOnes() {
        assertEquals(";com.example.one;com.example.two;", allowlistWithPackage("; com.example.one ;;", " com.example.two "))
    }
}
