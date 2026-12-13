package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun returnsTheDefaultProfileUntilOneIsWritten() {
        val store = ProfileStore(temporary.newFolder("mihomo"))
        assertEquals(ProfileStore.DEFAULT_PROFILE, store.read())
    }

    @Test
    fun writesTheProfileAtomically() {
        val home = temporary.newFolder("mihomo")
        val store = ProfileStore(home)
        val profile = "proxies: []\nrules:\n  - MATCH,DIRECT\n"
        store.write(profile)
        assertEquals(profile, store.read())
        assertEquals(listOf(ProfileStore.PROFILE), home.list()!!.toList())
    }

    @Test
    fun replacesAnExistingProfile() {
        val home = temporary.newFolder("mihomo")
        val store = ProfileStore(home)
        store.write("rules:\n  - MATCH,DIRECT\n")
        store.write("proxies: []\n")
        assertEquals("proxies: []\n", store.read())
        assertEquals(listOf(ProfileStore.PROFILE), home.list()!!.toList())
    }

    @Test
    fun prepareCreatesTheHomeAndUiDirectories() {
        val store = ProfileStore(temporary.newFolder("mihomo"))
        store.prepare()
        assertTrue(store.homeDir.isDirectory)
        assertTrue(store.uiDir.isDirectory)
    }
}
