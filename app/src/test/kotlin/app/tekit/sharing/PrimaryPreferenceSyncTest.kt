package app.tekit.sharing

import android.os.Bundle
import android.os.IBinder
import app.tekit.state.SharedPrimaryPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryPreferenceSyncTest {
    @Test
    fun `a dead Binder blocks dispatch even before the death callback clears its snapshot`() {
        val live = PrimaryPreferenceSync()
        var alive = true
        val connection = live.open("grant", bridge(isAlive = { alive })) { true }
        assertTrue(connection.publish(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)))
        assertTrue(connection.isLive())

        alive = false
        assertNull(live.liveConnection())
        assertFalse(connection.isLive())
        assertNull(connection.readPreferences())
    }

    @Test
    fun `connection loss clears preferences and rejects a late sync reply`() {
        val live = PrimaryPreferenceSync()
        val connection = live.open("grant", bridge()) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)

        assertNull(live.preferences.value)
        assertTrue(connection.publish(preferences))
        assertEquals(preferences, live.preferences.value)

        connection.close()
        assertNull(live.preferences.value)
        assertFalse(connection.publish(preferences))
        assertNull(live.preferences.value)
    }

    @Test
    fun `a late reply and close from the previous connection leave the replacement intact`() {
        val live = PrimaryPreferenceSync()
        val previous = live.open("grant", bridge()) { true }
        val old = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        assertTrue(previous.publish(old))

        val replacement = live.open("grant", bridge()) { true }
        val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        assertNull(live.preferences.value)
        assertTrue(replacement.publish(current))
        assertFalse(previous.publish(old))
        previous.close()
        assertEquals(current, live.preferences.value)
    }

    @Test
    fun `revocation clears the matching grant and prevents its in-flight sync from publishing`() {
        val live = PrimaryPreferenceSync()
        val connection = live.open("current grant", bridge()) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
        assertTrue(connection.publish(preferences))

        live.revoke("previous grant")
        assertEquals(preferences, live.preferences.value)
        live.revoke("current grant")
        assertNull(live.preferences.value)
        assertFalse(connection.publish(preferences))
        assertNull(live.preferences.value)
    }

    @Test
    fun `fresh reads require a synchronized connection and leave its published preferences in place`() {
        val live = PrimaryPreferenceSync()
        var reads = 0
        val connection = live.open("grant", bridge {
            reads++
            longArrayOf(0, 1)
        }) { true }
        val published = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)

        assertNull(live.liveConnection())
        assertNull(connection.readPreferences())
        assertEquals(0, reads)
        assertTrue(connection.publish(published))
        assertEquals(SharedPrimaryPreferences(false, true), live.liveConnection()?.readPreferences())
        assertEquals(1, reads)
        assertEquals(published, live.preferences.value)

        connection.close()
        assertNull(connection.readPreferences())
        assertEquals(1, reads)
    }

    @Test
    fun `a fresh reply from a replaced connection is discarded even on the same granted Binder`() {
        val live = PrimaryPreferenceSync()
        val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        lateinit var sharedBridge: IPrimaryBridge
        sharedBridge = bridge {
            val replacement = live.open("grant", sharedBridge) { true }
            assertTrue(replacement.publish(current))
            longArrayOf(1, 0)
        }
        val previous = live.open("grant", sharedBridge) { true }
        assertTrue(previous.publish(SharedPrimaryPreferences(true, false)))

        assertNull(previous.readPreferences())
        assertEquals(current, live.preferences.value)
    }

    @Test
    fun `a malformed or denied fresh read cannot return the published preferences`() {
        val live = PrimaryPreferenceSync()
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        var reads = 0
        val connection = live.open("grant", bridge {
            reads++
            if (reads == 1) longArrayOf(1, 2) else throw SecurityException("Grant revoked")
        }) { true }
        assertTrue(connection.publish(preferences))

        assertNull(connection.readPreferences())
        assertNull(connection.readPreferences())
        assertEquals(2, reads)
    }

    private fun bridge(
        isAlive: () -> Boolean = { true },
        read: () -> LongArray? = { error("Unexpected preference read") },
    ): IPrimaryBridge {
        val binder = Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { _, method, _ ->
            check(method.name == "isBinderAlive")
            isAlive()
        } as IBinder
        return object : IPrimaryBridge {
            override fun asBinder(): IBinder = binder
            override fun readPreferences(): LongArray? = read()
            override fun sync(nonce: String?, companion: IBinder?): Bundle? = error("Unexpected bridge sync")
        }
    }
}
