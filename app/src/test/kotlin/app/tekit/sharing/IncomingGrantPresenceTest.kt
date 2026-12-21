package app.tekit.sharing

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IncomingGrantPresenceTest {
    @Test
    fun watchesForASavedGrantAndReportsWhenItIsCleared() = runTest {
        val record = GrantRecord()
        val states = mutableListOf<Boolean>()
        val observer = launch { incomingGrantPresence(record.settings).collect { states += it } }
        runCurrent()
        assertEquals(listOf(false), states)

        record.write("grant")
        runCurrent()
        assertEquals(listOf(false, true), states)

        record.write("replacement")
        runCurrent()
        assertEquals(listOf(false, true), states)

        record.write(null)
        runCurrent()
        assertEquals(listOf(false, true, false), states)
        observer.cancelAndJoin()
        assertNull(record.listener)

        record.write("stored")
        assertTrue(incomingGrantPresence(record.settings).first())
        assertNull(record.listener)
    }

    @Test
    fun `the first refresh waits for selection and starts without a polling delay`() = runTest {
        val monitor = Monitor(this)
        runCurrent()

        val attempt = monitor.reserve("grant")
        runCurrent()
        assertTrue(monitor.refreshTimes.isEmpty())

        assertTrue(monitor.complete(attempt))
        runCurrent()
        assertEquals(listOf(0L), monitor.refreshTimes)
    }

    @Test
    fun `selection wakes the monitor before a delayed preference notification`() = runTest {
        val monitor = Monitor(this)
        runCurrent()

        val attempt = monitor.reserve("grant", notify = false)
        runCurrent()
        assertTrue(monitor.refreshTimes.isEmpty())

        assertTrue(monitor.complete(attempt))
        runCurrent()
        assertEquals(listOf(0L), monitor.refreshTimes)

        monitor.notifyRecordChanged()
        runCurrent()
        assertEquals(listOf(0L), monitor.refreshTimes)
    }

    @Test
    fun `failed selection never starts a refresh`() = runTest {
        val monitor = Monitor(this)
        runCurrent()

        val attempt = monitor.reserve("grant")
        runCurrent()
        assertFalse(monitor.complete(attempt) { false })
        runCurrent()
        assertTrue(monitor.refreshTimes.isEmpty())

        monitor.clearGrant()
        runCurrent()
        assertTrue(monitor.refreshTimes.isEmpty())
    }

    @Test
    fun `revoking a reserved grant prevents a late selection from waking the monitor`() = runTest {
        val monitor = Monitor(this)
        runCurrent()

        val attempt = monitor.reserve("grant")
        runCurrent()
        monitor.clearGrant()
        assertFalse(monitor.complete(attempt) { error("Revoked grant cannot be selected") })
        runCurrent()
        assertTrue(monitor.refreshTimes.isEmpty())
    }

    @Test
    fun `an unreadable grant does not stop the monitor from accepting a later URI`() = runTest {
        val record = GrantRecord("bad")
        record.unreadable = true
        val states = mutableListOf<Boolean>()
        val observer = launch {
            incomingGrantRefreshes(record.settings, MutableStateFlow(null), Any()).collect { states += it }
        }
        runCurrent()
        assertEquals(listOf(false), states)
        record.unreadable = false
        record.write("replacement")
        runCurrent()
        assertEquals(listOf(false, true), states)
        observer.cancelAndJoin()
    }

    @Test
    fun `a fresh process refreshes a stored grant immediately`() = runTest {
        val monitor = Monitor(this, initialUri = "stored")

        runCurrent()
        assertEquals(listOf(0L), monitor.refreshTimes)
    }

    @Test
    fun `selection wakes the monitor even when the record stays present`() = runTest {
        val monitor = Monitor(this, initialUri = "revoked")
        runCurrent()
        assertEquals(listOf(0L), monitor.refreshTimes)

        val attempt = monitor.reserve("replacement")
        assertTrue(monitor.complete(attempt))
        runCurrent()
        assertEquals(listOf(0L, 0L), monitor.refreshTimes)
    }

    private class Monitor(scope: TestScope, initialUri: String? = null) {
        private val lock = Any()
        private val approval = MutableStateFlow<IncomingStatusApproval?>(null)
        private val record = GrantRecord(initialUri)
        val refreshTimes = mutableListOf<Long>()

        init {
            val worker = scope.backgroundScope
            val now = { scope.testScheduler.currentTime }
            val refreshes = CompanionRefreshes(worker, currentConnection = { null }, now = now)
            worker.launch {
                monitorCompanionProfile(incomingGrantRefreshes(record.settings, approval, lock), refreshes) {
                    refreshTimes += now()
                }
            }
        }

        fun reserve(uri: String, notify: Boolean = true): IncomingStatusApproval = synchronized(lock) {
            val attempt = IncomingStatusApproval(uri)
            approval.value = attempt
            record.write(uri, notify)
            attempt
        }

        fun notifyRecordChanged() = record.notifyChanged()

        fun complete(attempt: IncomingStatusApproval, select: () -> Boolean = { true }): Boolean = synchronized(lock) {
            val accepted = attempt.tryComplete(approval.value, record.uri, verifyGrant = { true }, select = select)
            if (accepted) approval.value = null
            accepted
        }

        fun clearGrant() {
            synchronized(lock) {
                approval.value = null
                // The preference listener can be delayed when revocation runs on a worker.
                record.write(null, notify = false)
            }
        }
    }

    private class GrantRecord(initialUri: String? = null) {
        var unreadable = false
        var uri = initialUri
            private set
        var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
            private set
        private val type = SharedPreferences::class.java
        val settings = type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "contains" -> args?.single() == "incoming" && uri != null
                "getString" -> {
                    assertEquals("incoming", args?.get(0))
                    if (unreadable) throw ClassCastException("Not a string")
                    uri ?: args?.get(1)
                }
                "registerOnSharedPreferenceChangeListener" -> {
                    listener = args?.single() as SharedPreferences.OnSharedPreferenceChangeListener
                    null
                }
                "unregisterOnSharedPreferenceChangeListener" -> {
                    assertSame(listener, args?.single())
                    listener = null
                    null
                }
                else -> error("Unexpected SharedPreferences call: ${method.name}")
            }
        })

        fun write(uri: String?, notify: Boolean = true) {
            this.uri = uri
            if (notify) notifyChanged()
        }

        fun notifyChanged() {
            listener?.onSharedPreferenceChanged(settings, "incoming")
        }
    }
}
