package app.tekit.sharing

import android.os.Bundle
import android.os.IBinder
import app.tekit.state.SharedPrimaryPreferences
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryPreferenceSyncTest {
    @Test
    fun `a response arriving at the deadline applies neither preferences nor TUN status`() = runBlocking {
        var now = 1_000L
        val live = PrimaryPreferenceSync { now }
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
        val first = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        val late = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
        var coreTun = CORE_STOPPED

        now = 1_100L
        assertTrue(connection.acceptSync(PrimarySyncReply(first, CORE_READY)) {
            assertNull(live.preferences.value)
            coreTun = CORE_READY
        })
        assertEquals(first, live.preferences.value)
        assertEquals(CORE_READY, coreTun)

        val observed = mutableListOf<SharedPrimaryPreferences?>()
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            live.preferences.collect { observed += it }
        }
        try {
            now = 7_100L
            assertFalse(connection.acceptSync(PrimarySyncReply(late, CORE_STOPPED)) {
                error("Expired response must not apply TUN status")
            })
            assertEquals(listOf(first, null), observed)
            assertNull(live.preferences.value)
            assertEquals(CORE_READY, coreTun)
        } finally {
            observer.cancel()
        }
    }

    @Test
    fun `detecting a dead Binder clears the snapshot before the death callback`() {
        val live = PrimaryPreferenceSync { 0L }
        var alive = true
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge(isAlive = { alive })) { true }
        assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)))
        assertTrue(connection.isLive())

        alive = false
        assertNull(live.liveConnection())
        assertNull(live.preferences.value)
        assertFalse(connection.isLive())
        assertNull(connection.readPreferences())
    }

    @Test
    fun `VPN intent checks expire the connection before the monitor runs`() {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
        assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)))

        now = 5_999L
        assertTrue(connection.matchesVpnIntent(true))
        now = 6_000L
        assertFalse(connection.matchesVpnIntent(true))
        assertNull(live.preferences.value)
        assertFalse(connection.isOpen())
    }

    @Test
    fun `both VPN switch values require the local grant even with a live Binder`() {
        for (wanted in listOf(false, true)) {
            val live = PrimaryPreferenceSync { 0L }
            var allowed = true
            val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) { allowed }
            assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = wanted)))
            assertTrue(connection.canApplyVpnIntent(wanted))

            allowed = false
            assertTrue(connection.matchesVpnIntent(wanted))
            assertFalse(connection.canApplyVpnIntent(wanted))
            assertNull(live.preferences.value)
            assertFalse(connection.isOpen())
        }
    }

    @Test
    fun `an exception verifying the local grant closes the matching VPN intent connection`() {
        val live = PrimaryPreferenceSync { 0L }
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) {
            throw SecurityException("Grant unavailable")
        }
        assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)))

        assertFalse(connection.canApplyVpnIntent(true))
        assertNull(live.preferences.value)
        assertFalse(connection.isOpen())
    }

    @Test
    fun `VPN intent verification rejects a session that expires during the grant check`() {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) {
            now = 6_000L
            true
        }
        assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)))

        assertFalse(connection.canApplyVpnIntent(false))
        assertNull(live.preferences.value)
    }

    @Test
    fun `a grant result from the old connection preserves a replacement with the same VPN intent`() {
        for (allowed in listOf(false, true)) {
            val live = PrimaryPreferenceSync { 0L }
            val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
            val sharedBridge = bridge()
            lateinit var replacement: PrimaryPreferenceSync.Connection
            val previous = live.connect("grant", StatusGrant(10, "grant"), sharedBridge) {
                replacement = live.connect("grant", StatusGrant(10, "grant"), sharedBridge) { true }
                assertTrue(replacement.accept(preferences))
                allowed
            }
            assertTrue(previous.accept(preferences))

            assertFalse(previous.canApplyVpnIntent(true))
            assertSame(replacement, live.liveConnection())
            assertEquals(preferences, live.preferences.value)
            assertTrue(replacement.canApplyVpnIntent(true))
        }
    }

    @Test
    fun `VPN intent changes on the current connection invalidate a pending policy check`() {
        val live = PrimaryPreferenceSync { 0L }
        val enabled = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        val disabled = enabled.copy(vpnWanted = false)
        lateinit var connection: PrimaryPreferenceSync.Connection
        connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) {
            assertTrue(connection.accept(disabled))
            true
        }
        assertTrue(connection.accept(enabled))

        assertFalse(connection.canApplyVpnIntent(true))
        assertSame(connection, live.liveConnection())
        assertEquals(disabled, live.preferences.value)
    }

    @Test
    fun `a sync refreshes the deadline and an expired connection requires a replacement`() {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        val previous = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        assertTrue(previous.accept(preferences))

        now = 5_999L
        assertTrue(previous.accept(preferences))
        now = 6_000L
        assertSame(previous, live.liveConnection())
        now = 11_999L
        assertNull(live.liveConnection())
        assertNull(live.preferences.value)
        assertFalse(previous.accept(preferences))

        val replacement = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
        assertNull(live.liveConnection())
        assertTrue(replacement.accept(preferences))
        assertFalse(previous.isLive())
        assertSame(replacement, live.liveConnection())
        assertEquals(preferences, live.preferences.value)
    }

    @Test
    fun `connection loss clears preferences and rejects a late sync reply`() {
        val live = PrimaryPreferenceSync { 0L }
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)

        assertNull(live.preferences.value)
        assertTrue(connection.accept(preferences))
        assertEquals(preferences, live.preferences.value)

        connection.close()
        assertNull(live.preferences.value)
        assertFalse(connection.accept(preferences))
        assertNull(live.preferences.value)
    }

    @Test
    fun `a late reply and close from the previous connection leave the replacement intact`() {
        val live = PrimaryPreferenceSync { 0L }
        val previous = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
        val old = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        assertTrue(previous.accept(old))
        assertTrue(previous.matchesVpnIntent(false))

        val replacement = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
        val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        assertNull(live.preferences.value)
        assertTrue(replacement.accept(current))
        assertFalse(previous.matchesVpnIntent(true))
        assertTrue(replacement.matchesVpnIntent(true))
        assertFalse(previous.accept(old))
        previous.close()
        assertEquals(current, live.preferences.value)
    }

    @Test
    fun `a blocked refresh allows a replacement once its connection expires`() = runBlocking {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        val refreshes = CompanionRefreshes(CoroutineScope(coroutineContext + Dispatchers.Unconfined)) { now }
        val grant = StatusGrant(10, "grant")
        val previous = live.connect("grant", grant, bridge()) { true }
        val old = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        val blockedReply = CompletableDeferred<Unit>()
        val lateAccepted = CompletableDeferred<Boolean>()
        assertTrue(previous.accept(old))

        try {
            refreshes.tick { attempt ->
                assertTrue(attempt.tryBind(previous))
                blockedReply.await()
                lateAccepted.complete(previous.accept(old))
                previous.close()
            }
            now = 5_999L
            refreshes.tick { error("Only one refresh can run on a live connection") }
            assertEquals(old, live.preferences.value)

            now = 6_000L
            refreshes.tick { attempt ->
                assertNull(live.preferences.value)
                val replacement = checkNotNull(live.open("grant", grant, bridge(), attempt) { true })
                assertTrue(replacement.accept(current))
            }
            assertEquals(current, live.preferences.value)
        } finally {
            blockedReply.complete(Unit)
        }
        assertFalse(lateAccepted.await())
        assertEquals(current, live.preferences.value)
    }

    @Test
    fun `only two stalled refreshes can remain in flight and releasing one allows recovery`() = runBlocking {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        val refreshes = CompanionRefreshes(CoroutineScope(coroutineContext + Dispatchers.Unconfined)) { now }
        val grant = StatusGrant(10, "grant")
        val firstReply = CompletableDeferred<Unit>()
        val secondReply = CompletableDeferred<Unit>()

        try {
            refreshes.tick { attempt ->
                checkNotNull(live.open("grant", grant, bridge(), attempt) { true })
                firstReply.await()
            }

            now = 6_000L
            lateinit var second: PrimaryPreferenceSync.Connection
            refreshes.tick { attempt ->
                second = checkNotNull(live.open("grant", grant, bridge(), attempt) { true })
                secondReply.await()
            }
            assertTrue(second.isOpen())
            now = 12_000L
            assertNull(live.liveConnection())
            repeat(3) { refreshes.tick { error("Both refresh slots are occupied") } }

            firstReply.complete(Unit)
            val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
            refreshes.tick { attempt ->
                val replacement = checkNotNull(live.open("grant", grant, bridge(), attempt) { true })
                assertTrue(replacement.accept(current))
            }
            assertEquals(current, live.preferences.value)
        } finally {
            firstReply.complete(Unit)
            secondReply.complete(Unit)
        }
    }

    @Test
    fun `an open can finish before its deadline but expires at the deadline without a monitor tick`() = runBlocking {
        for (finishedAt in listOf(5_999L, 6_000L)) {
            var now = 0L
            val live = PrimaryPreferenceSync { now }
            val refreshes = CompanionRefreshes(CoroutineScope(coroutineContext + Dispatchers.Unconfined)) { now }
            val grant = StatusGrant(10, "grant")
            val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
            val blockedQuery = CompletableDeferred<Unit>()

            try {
                refreshes.tick { attempt ->
                    blockedQuery.await()
                    live.open("grant", grant, bridge(), attempt) { true }?.let {
                        assertTrue(it.accept(preferences))
                    }
                }
                now = 5_999L
                refreshes.tick { error("The first open is still within its deadline") }
                assertNull(live.preferences.value)

                now = finishedAt
                blockedQuery.complete(Unit)
                assertEquals(preferences.takeIf { finishedAt == 5_999L }, live.preferences.value)
            } finally {
                blockedQuery.complete(Unit)
            }
        }
    }

    @Test
    fun `two stalled opens wait for a free slot and their late results leave the replacement intact`() = runBlocking {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        val refreshes = CompanionRefreshes(CoroutineScope(coroutineContext + Dispatchers.Unconfined)) { now }
        val grant = StatusGrant(10, "grant")
        val firstQuery = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondQuery = CompletableDeferred<Unit>()

        try {
            refreshes.tick { attempt ->
                firstQuery.await()
                assertNull(live.open("grant", grant, bridge(), attempt) { true })
            }
            now = 6_000L
            refreshes.tick { attempt ->
                secondStarted.complete(Unit)
                secondQuery.await()
                assertNull(live.open("grant", grant, bridge(), attempt) { true })
            }
            assertTrue(secondStarted.isCompleted)
            now = 12_000L
            repeat(3) { refreshes.tick { error("Both query slots are occupied") } }

            firstQuery.complete(Unit)
            val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
            lateinit var replacement: PrimaryPreferenceSync.Connection
            refreshes.tick { attempt ->
                replacement = checkNotNull(live.open("grant", grant, bridge(), attempt) { true })
                assertTrue(replacement.accept(current))
            }
            secondQuery.complete(Unit)
            assertSame(replacement, live.liveConnection())
            assertEquals(current, live.preferences.value)
        } finally {
            firstQuery.complete(Unit)
            secondQuery.complete(Unit)
        }
    }

    @Test
    fun `revocation clears the matching grant and prevents its in-flight sync from publishing`() {
        val live = PrimaryPreferenceSync { 0L }
        val connection = live.connect("current grant", StatusGrant(10, "current grant"), bridge()) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
        assertTrue(connection.accept(preferences))

        live.revoke("previous grant")
        assertEquals(preferences, live.preferences.value)
        live.revoke("current grant")
        assertFalse(connection.matchesVpnIntent(true))
        assertFalse(connection.matchesVpnIntent(false))
        assertNull(live.preferences.value)
        assertFalse(connection.accept(preferences))
        assertNull(live.preferences.value)
    }

    @Test
    fun `fresh reads require a synchronized connection and leave its snapshot and deadline in place`() {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        var reads = 0
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge {
            reads++
            longArrayOf(0, 1)
        }) { true }
        val published = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)

        assertNull(live.liveConnection())
        assertNull(connection.readPreferences())
        assertEquals(0, reads)
        assertTrue(connection.accept(published))
        now = 5_999L
        assertEquals(SharedPrimaryPreferences(false, true), live.liveConnection()?.readPreferences())
        assertEquals(1, reads)
        assertEquals(published, live.preferences.value)

        now = 6_000L
        assertNull(connection.readPreferences())
        assertNull(live.preferences.value)
        assertEquals(1, reads)
    }

    @Test
    fun `a valid or invalid read from the replaced connection leaves the replacement intact`() {
        for (values in listOf(longArrayOf(1, 0), longArrayOf(1, 2))) {
            val live = PrimaryPreferenceSync { 0L }
            val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
            lateinit var replacement: PrimaryPreferenceSync.Connection
            lateinit var sharedBridge: IPrimaryBridge
            sharedBridge = bridge {
                replacement = live.connect("grant", StatusGrant(10, "grant"), sharedBridge) { true }
                assertTrue(replacement.accept(current))
                values
            }
            val previous = live.connect("grant", StatusGrant(10, "grant"), sharedBridge) { true }
            assertTrue(previous.accept(SharedPrimaryPreferences(true, false)))

            assertNull(previous.readPreferences())
            assertSame(replacement, live.liveConnection())
            assertEquals(current, live.preferences.value)
        }
    }

    @Test
    fun `a malformed unavailable or denied fresh read closes the connection`() {
        val reads: List<() -> LongArray?> = listOf(
            { longArrayOf(1, 2) },
            { longArrayOf() },
            { throw SecurityException("Grant revoked") },
        )
        for (read in reads) {
            val live = PrimaryPreferenceSync { 0L }
            val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
            val connection = live.connect("grant", StatusGrant(10, "grant"), bridge(read = read)) { true }
            assertTrue(connection.accept(preferences))

            assertNull(connection.readPreferences())
            assertNull(live.preferences.value)
            assertFalse(connection.matchesVpnIntent(true))
            assertFalse(connection.accept(preferences))
        }
    }

    @Test
    fun `the grant must be active before and after reading preferences`() {
        for (allowedBeforeRead in listOf(false, true)) {
            val live = PrimaryPreferenceSync { 0L }
            var allowed = allowedBeforeRead
            var reads = 0
            val connection = live.connect("grant", StatusGrant(10, "grant"), bridge {
                reads++
                allowed = false
                longArrayOf(1, 1)
            }) { allowed }
            assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)))

            assertNull(connection.readPreferences())
            assertEquals(if (allowedBeforeRead) 1 else 0, reads)
            assertNull(live.preferences.value)
            assertFalse(connection.isOpen())
        }
    }

    @Test
    fun `a valid read that returns at the deadline clears the expired snapshot`() {
        var now = 0L
        val live = PrimaryPreferenceSync { now }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge {
            now = 6_000L
            longArrayOf(1, 0)
        }) { true }
        assertTrue(connection.accept(preferences))

        assertNull(connection.readPreferences())
        assertNull(live.preferences.value)
        assertFalse(connection.isLive())
    }

    @Test
    fun `Dock requires a synchronized connection and sends its nonce even with VPN off`() {
        val live = PrimaryPreferenceSync { 0L }
        val requests = mutableListOf<String?>()
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge(openDock = {
            requests += it
            true
        })) { true }

        assertNull(live.liveConnection())
        assertFalse(connection.openDock())
        assertTrue(requests.isEmpty())

        val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        assertTrue(connection.acceptSync(PrimarySyncReply(preferences, CORE_STOPPED)) {})
        assertTrue(connection.openDock())
        assertEquals(listOf(connection.nonce), requests)
    }

    @Test
    fun `a live snapshot cannot authorize a settings link after local profile access is lost`() {
        val live = PrimaryPreferenceSync { 0L }
        var selected = true
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) { selected }
        assertFalse(connection.hasCurrentGrant())
        assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)))
        assertTrue(connection.hasCurrentGrant())

        selected = false
        assertTrue(connection.isLive())
        assertFalse(connection.hasCurrentGrant())
        assertNull(live.preferences.value)
        assertNull(live.liveConnection())
    }

    @Test
    fun `Dock rejects a revoked grant or a connection that expires during grant verification`() {
        for (grantRevoked in listOf(false, true)) {
            var now = 0L
            val live = PrimaryPreferenceSync { now }
            val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) {
                if (!grantRevoked) now = 6_000L
                !grantRevoked
            }
            assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)))

            assertFalse(connection.openDock())
            assertNull(live.liveConnection())
        }
    }

    @Test
    fun `a same-grant replacement cannot dispatch a pending Dock request from the old connection`() {
        val live = PrimaryPreferenceSync { 0L }
        val grant = StatusGrant(10, "grant")
        val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        val requests = mutableListOf<String?>()
        val sharedBridge = bridge(openDock = {
            requests += it
            true
        })
        lateinit var replacement: PrimaryPreferenceSync.Connection
        val previous = live.connect("grant", grant, sharedBridge) {
            replacement = live.connect("grant", grant, sharedBridge) { true }
            assertTrue(replacement.accept(preferences))
            true
        }
        assertTrue(previous.accept(preferences))

        assertFalse(previous.openDock())
        assertTrue(requests.isEmpty())
        assertSame(replacement, live.liveConnection())
        assertFalse(previous.nonce == replacement.nonce)
        assertTrue(replacement.openDock())
        assertEquals(listOf(replacement.nonce), requests)
    }

    private fun PrimaryPreferenceSync.connect(
        uri: String,
        grant: StatusGrant,
        bridge: IPrimaryBridge,
        isGrantActive: () -> Boolean,
    ): PrimaryPreferenceSync.Connection =
        checkNotNull(open(uri, grant, bridge, CompanionRefreshes.Attempt { 0L }, isGrantActive))

    private fun PrimaryPreferenceSync.Connection.accept(preferences: SharedPrimaryPreferences): Boolean =
        acceptSync(PrimarySyncReply(preferences, CORE_READY)) {}

    private fun bridge(
        isAlive: () -> Boolean = { true },
        openDock: (String?) -> Boolean = { throw AssertionError("Unexpected Dock request") },
        read: () -> LongArray? = { error("Unexpected preference read") },
    ): IPrimaryBridge {
        val binder = Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { _, method, _ ->
            check(method.name == "isBinderAlive")
            isAlive()
        } as IBinder
        return object : IPrimaryBridge {
            override fun asBinder(): IBinder = binder
            override fun readPreferences(): LongArray? = read()
            override fun sync(nonce: String?, companion: ICompanionEndpoint?): Bundle? = error("Unexpected bridge sync")
            override fun openDock(nonce: String?): Boolean = openDock.invoke(nonce)
        }
    }
}
