package app.tekit.companion

import android.os.Bundle
import android.os.IBinder
import app.tekit.protocol.ErrorCode
import app.tekit.sharing.IPrimaryBridge
import app.tekit.sharing.PrimaryPreferenceSync
import app.tekit.sharing.PrimarySyncReply
import app.tekit.sharing.StatusGrant
import app.tekit.sharing.CORE_READY
import app.tekit.state.SharedPrimaryPreferences
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockCompanionWaitTest {
    @Test
    fun companionDockWaitIsBounded() {
        assertTrue(DockCompanionWait.hasTimeLeft(0L, attaching = false))
        assertTrue(DockCompanionWait.hasTimeLeft(4_999L, attaching = false))
        assertFalse(DockCompanionWait.hasTimeLeft(5_000L, attaching = false))
    }

    @Test
    fun attachingDaemonGetsALongerBoundedWait() {
        assertEquals(5_000L, DockCompanionWait.timeoutMs(attaching = false))
        assertEquals(60_000L, DockCompanionWait.timeoutMs(attaching = true))
        assertTrue(DockCompanionWait.hasTimeLeft(30_000L, attaching = true))
        assertFalse(DockCompanionWait.hasTimeLeft(60_000L, attaching = true))
    }

    @Test
    fun companionRetriesOnlyAttachRaceFailures() {
        assertTrue(DockCompanionWait.isRetryable(ErrorCode.UNAVAILABLE))
        assertTrue(DockCompanionWait.isRetryable(ErrorCode.DISCONNECTED))
        assertTrue(DockCompanionWait.isRetryable(ErrorCode.PERMISSION_DENIED))
        assertFalse(DockCompanionWait.isRetryable(ErrorCode.BAD_REQUEST))
        assertFalse(DockCompanionWait.isRetryable(ErrorCode.INTERNAL))
        assertFalse(DockCompanionWait.isRetryable(ErrorCode.TIMEOUT))
    }

    @Test
    fun replacementWithIdenticalPreferencesCannotDispatchThePreviousGesture() = runBlocking {
        val sync = PrimaryPreferenceSync()
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        fun connect() = sync.open("grant", StatusGrant(10, "grant"), bridge()) { true }.also {
            assertTrue(it.acceptSync(PrimarySyncReply(preferences, CORE_READY), 0, { 1 }) {})
        }
        val connection = connect()
        var dispatched = false

        dispatchDockIfPrimaryLive(
            readPreferences = {
                connection.readPreferences().also { fresh ->
                    assertEquals(preferences, fresh)
                    connect()
                }
            },
            primaryIsLive = connection::isLive,
        ) { dispatched = true }

        assertEquals(preferences, sync.preferences.value)
        assertFalse(dispatched)
    }

    private fun bridge(): IPrimaryBridge {
        val binder = Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { _, method, _ ->
            check(method.name == "isBinderAlive")
            true
        } as IBinder
        return object : IPrimaryBridge {
            override fun asBinder(): IBinder = binder
            override fun readPreferences(): LongArray = longArrayOf(1, 0)
            override fun sync(nonce: String?, companion: IBinder?): Bundle? = error("Unexpected bridge sync")
        }
    }
}
