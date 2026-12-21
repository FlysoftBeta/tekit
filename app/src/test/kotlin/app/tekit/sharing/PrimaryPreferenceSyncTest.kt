package app.tekit.sharing

import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.ui.AccessibilityHealth
import java.io.Closeable
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryPreferenceSyncTest {
    @Test
    fun `pairing selects the queried bridge and waits for sync to publish preferences`() = runBlocking {
        val live = preferenceSync { 0L }
        val grant = StatusGrant(10, "grant")
        val callbacks = BinderCallbacks()
        val remote = bridge(callbacks = callbacks)
        val endpoint = SimulatedEndpoint()
        val startedIn = live.currentManagementGeneration()
        var queries = 0

        val result = acceptStatusGrant(
            queryScope = this,
            deadlineMs = PAIRING_WINDOW_MS,
            nowMs = { 0L },
            reserve = { it() },
            query = {
                queries++
                remote
            },
            complete = { verified, stillAccepting ->
                live.open(
                    grant.token, grant, verified, startedIn, { endpoint },
                    canSelect = { stillAccepting() },
                    selectWithGrant = { it() },
                    isGrantActive = { true },
                ) != null
            },
            discard = { error("Verified grant was discarded") },
        )

        assertEquals(StatusGrantAcceptance.Accepted, result)
        assertEquals(1, queries)
        val connection = checkNotNull(live.currentConnection())
        assertSame(remote.asBinder(), connection.binder)
        assertSame(connection, callbacks.recipients.single())
        assertNull(live.preferences.value)
        assertNull(live.liveConnection())

        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        assertTrue(connection.accept(preferences))
        assertEquals(preferences, live.preferences.value)
        assertSame(connection, live.liveConnection())
    }

    @Test
    fun `a rejected query discards the reservation without attempting selection`() = runBlocking {
        var reserved = false
        val result = acceptStatusGrant(
            queryScope = this,
            deadlineMs = PAIRING_WINDOW_MS,
            nowMs = { 0L },
            reserve = { stillAccepting ->
                reserved = stillAccepting()
                reserved
            },
            query = { null },
            complete = { _, _ -> error("There is no bridge to select") },
            discard = {
                assertTrue(reserved)
                reserved = false
            },
        )

        assertEquals(StatusGrantAcceptance.Failed, result)
        assertFalse(reserved)
    }

    @Test
    fun `a response arriving at the deadline applies neither preferences nor TUN status`() = runBlocking {
        var now = 1_000L
        val live = preferenceSync { now }
        val endpoint = SimulatedEndpoint { assertNull(live.preferences.value) }
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge(), endpoint) { true }
        val first = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        val late = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)

        now = 1_100L
        assertTrue(connection.acceptSync(PrimarySyncReply(first, CORE_READY)))
        assertEquals(first, live.preferences.value)
        assertEquals(listOf(CORE_READY), endpoint.coreTunReplies)

        val observed = mutableListOf<SharedPrimaryPreferences?>()
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            live.preferences.collect { observed += it }
        }
        try {
            now = 7_100L
            assertFalse(connection.acceptSync(PrimarySyncReply(late, CORE_STOPPED)))
            assertEquals(listOf(first, null), observed)
            assertNull(live.preferences.value)
            assertEquals(listOf(CORE_READY), endpoint.coreTunReplies)
        } finally {
            observer.cancel()
        }
    }

    @Test
    fun `sync checks the grant and releases the selected connection when Primary returns no reply`() {
        for (grantActive in listOf(false, true)) {
            val live = PrimaryPreferenceSync(now = { 0L }, accessibilityConnected = { true })
            val callbacks = BinderCallbacks()
            val reverseBinder = Proxy.newProxyInstance(
                ICompanionEndpoint::class.java.classLoader, arrayOf(ICompanionEndpoint::class.java),
            ) { _, method, _ -> error("Unexpected reverse Binder method ${method.name}") } as ICompanionEndpoint
            val endpoint = SimulatedEndpoint(reverseBinder)
            val requests = mutableListOf<String?>()
            val remote = bridge(callbacks = callbacks, sync = { nonce, callback, accessibilityConnected ->
                assertSame(reverseBinder, callback)
                assertTrue(accessibilityConnected)
                requests += nonce
                null
            })
            val connection = live.connect("grant", StatusGrant(10, "grant"), remote, endpoint) { grantActive }
            assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)))
            val descriptor = SimulatedResource()
            val lookup = endpoint.publish(descriptor)

            assertFalse(connection.sync())
            assertEquals(if (grantActive) listOf(connection.nonce) else emptyList<String>(), requests)
            assertNull(live.preferences.value)
            assertNull(live.currentConnection())
            assertReleased(endpoint, descriptor, lookup, callbacks)
        }
    }

    @Test
    fun `detecting a dead Binder clears the snapshot before the death callback`() {
        val live = preferenceSync { 0L }
        var alive = true
        val callbacks = BinderCallbacks()
        val endpoint = SimulatedEndpoint()
        val remote = bridge(isAlive = { alive }, callbacks = callbacks)
        val connection = live.connect("grant", StatusGrant(10, "grant"), remote, endpoint) { true }
        assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)))
        assertTrue(connection.isLive())

        alive = false
        assertNull(live.liveConnection())
        assertEquals(1, endpoint.closes)
        assertEquals(0, callbacks.recipients.size)
        assertNull(live.preferences.value)
        assertFalse(connection.isLive())
        assertNull(connection.readPreferences())
    }

    @Test
    fun `a snapshot read cannot use a replacement even when its preferences are equal`() {
        val live = preferenceSync { 0L }
        val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        val grant = StatusGrant(10, "grant")
        val remote = bridge()
        lateinit var replacement: PrimaryPreferenceSync.Connection
        val previous = live.connect("grant", grant, remote) {
            replacement = live.connect("grant", grant, remote) { true }
            assertTrue(replacement.accept(preferences.copy()))
            true
        }
        assertTrue(previous.accept(preferences))

        assertNull(previous.synchronizedPreferences())
        assertEquals(preferences, replacement.synchronizedPreferences())
        assertSame(replacement, live.liveConnection())
        assertEquals(preferences, live.preferences.value)
        assertNotEquals(
            CompanionStatusView.Ready(previous, preferences),
            CompanionStatusView.Ready(replacement, preferences.copy()),
        )
    }

    @Test
    fun `the page reads the reply accepted while checking the displayed connection's grant`() {
        val live = preferenceSync { 0L }
        val earlier = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        val latest = earlier.copy(autoActivation = true)
        lateinit var connection: PrimaryPreferenceSync.Connection
        connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) {
            assertTrue(connection.accept(latest))
            true
        }
        assertTrue(connection.accept(earlier))

        assertEquals(latest, connection.synchronizedPreferences())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the page hides stale preferences and accessibility during a stalled refresh`() = runTest {
        val original = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        for (updated in listOf(null, original.copy(autoActivation = true))) {
            val live = preferenceSync { 0L }
            val connection = live.connect("grant", StatusGrant(10, "grant"), bridge()) { true }
            assertTrue(connection.accept(original))
            val seen = mutableListOf<Pair<CompanionStatusView, AccessibilityHealth>>()
            val blockedRead = CompletableDeferred<Unit>()
            var reads = 0
            val refresh = backgroundScope.launch {
                observeCompanionConnection(
                    preferences = live.preferences,
                    displayedStatus = { seen.lastOrNull()?.first ?: CompanionStatusView.Unavailable },
                    showStatus = { view, health -> seen += view to health },
                    readStatus = {
                        val preferences = connection.synchronizedPreferences()
                        val result = if (preferences != null) {
                            CompanionStatusView.Ready(connection, preferences) to AccessibilityHealth.DISABLED
                        } else {
                            CompanionStatusView.Unavailable to AccessibilityHealth.UNAVAILABLE
                        }
                        reads++
                        if (reads == 2) withContext(NonCancellable) { blockedRead.await() }
                        result
                    },
                )
            }
            val ready = CompanionStatusView.Ready(connection, original) to AccessibilityHealth.DISABLED
            val unavailable = CompanionStatusView.Unavailable to AccessibilityHealth.UNAVAILABLE
            try {
                runCurrent()
                assertEquals(listOf(ready), seen)
                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(2, reads)

                if (updated == null) connection.close() else assertTrue(connection.accept(updated))
                runCurrent()
                assertEquals(listOf(ready, unavailable), seen)
                assertEquals(2, reads)

                blockedRead.complete(Unit)
                runCurrent()
                val expected = if (updated != null) {
                    CompanionStatusView.Ready(connection, updated) to AccessibilityHealth.DISABLED
                } else {
                    unavailable
                }
                assertEquals(expected, seen.last())
                assertEquals(1, seen.count { it == ready })
                assertEquals(3, reads)
            } finally {
                refresh.cancel()
                blockedRead.complete(Unit)
            }
        }
    }

    @Test
    fun `a lost grant hides synchronized preferences until the authorized replacement syncs`() {
        var grantAvailable = true
        val live = preferenceSync { 0L }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        val grant = StatusGrant(10, "grant")
        val connection = live.connect("grant", grant, bridge()) { grantAvailable }
        assertTrue(connection.accept(preferences))
        assertEquals(preferences, connection.synchronizedPreferences())

        grantAvailable = false
        assertNull(connection.synchronizedPreferences())
        assertNull(live.preferences.value)

        grantAvailable = true
        val recovered = live.connect("grant", grant, bridge()) { grantAvailable }
        assertNull(recovered.synchronizedPreferences())
        assertTrue(recovered.accept(preferences))
        assertNull(connection.synchronizedPreferences())
        assertEquals(preferences, recovered.synchronizedPreferences())
    }

    @Test
    fun `VPN intent checks expire the connection before the monitor runs`() {
        var now = 0L
        val live = preferenceSync { now }
        val callbacks = BinderCallbacks()
        val endpoint = SimulatedEndpoint()
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge(callbacks = callbacks), endpoint) { true }
        assertTrue(connection.accept(SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)))
        val descriptor = SimulatedResource()
        val lookup = endpoint.publish(descriptor)

        now = 5_999L
        assertTrue(connection.matchesVpnIntent(true))
        now = 6_000L
        assertFalse(connection.matchesVpnIntent(true))
        assertReleased(endpoint, descriptor, lookup, callbacks)
        assertNull(live.preferences.value)
        assertFalse(connection.isOpen())
        connection.close()
        assertReleased(endpoint, descriptor, lookup, callbacks)
    }

    @Test
    fun `both VPN switch values require the local grant even with a live Binder`() {
        for (wanted in listOf(false, true)) {
            val live = preferenceSync { 0L }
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
        val live = preferenceSync { 0L }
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
        val live = preferenceSync { now }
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
            val live = preferenceSync { 0L }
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
        val live = preferenceSync { 0L }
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
        val live = preferenceSync { now }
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `management loss clears the selected connection and releases its resources on the worker`() = runTest {
        val live = preferenceSync { 0L }
        val callbacks = BinderCallbacks()
        val grant = StatusGrant(10, "grant")
        val remote = bridge(callbacks = callbacks)
        val endpoint = SimulatedEndpoint()
        val connection = live.connect(grant.token, grant, remote, endpoint) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
        assertTrue(connection.accept(preferences))
        val descriptor = SimulatedResource()
        val lookup = endpoint.publish(descriptor)

        live.onManagementLost(backgroundScope)

        assertNull(live.currentConnection())
        assertNull(live.preferences.value)
        assertFalse(connection.accept(preferences))
        assertEquals(0, endpoint.closes)
        assertEquals(0, descriptor.closes)
        assertEquals(0, lookup.closes)

        runCurrent()

        assertReleased(endpoint, descriptor, lookup, callbacks)
    }

    @Test
    fun `a late reply and close from the previous connection leave the replacement intact`() {
        val live = preferenceSync { 0L }
        val callbacks = BinderCallbacks()
        val remote = bridge(callbacks = callbacks)
        val previousEndpoint = SimulatedEndpoint()
        val previous = live.connect("grant", StatusGrant(10, "grant"), remote, previousEndpoint) { true }
        val old = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        assertTrue(previous.accept(old))
        assertTrue(previous.matchesVpnIntent(false))
        val staleDeath = callbacks.recipients.single()

        val replacementEndpoint = SimulatedEndpoint()
        val replacement = live.connect("grant", StatusGrant(10, "grant"), remote, replacementEndpoint) { true }
        val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        assertNull(live.preferences.value)
        assertTrue(replacement.accept(current))
        val descriptor = SimulatedResource()
        val lookup = replacementEndpoint.publish(descriptor)
        assertFalse(previous.matchesVpnIntent(true))
        assertTrue(replacement.matchesVpnIntent(true))
        assertFalse(previous.accept(old))
        staleDeath.binderDied()
        previous.close()
        assertSame(replacement, live.liveConnection())
        assertEquals(current, live.preferences.value)
        assertEquals(1, previousEndpoint.closes)
        assertEquals(0, replacementEndpoint.closes)
        assertEquals(0, descriptor.closes)
        assertEquals(0, lookup.closes)
        callbacks.recipients.single().binderDied()
        assertNull(live.preferences.value)
        assertReleased(replacementEndpoint, descriptor, lookup, callbacks)
    }

    @Test
    fun `a blocked refresh allows a replacement once its connection expires`() = runBlocking {
        var now = 0L
        val live = preferenceSync { now }
        val refreshes = CompanionRefreshes(
            CoroutineScope(coroutineContext + Dispatchers.Unconfined), live::currentConnection,
        ) { now }
        val grant = StatusGrant(10, "grant")
        val previous = live.connect("grant", grant, bridge()) { true }
        val old = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
        val blockedReply = CompletableDeferred<Unit>()
        val lateAccepted = CompletableDeferred<Boolean>()
        assertTrue(previous.accept(old))

        try {
            refreshes.tick(true) { attempt ->
                assertTrue(attempt.tryBind(previous))
                blockedReply.await()
                lateAccepted.complete(previous.accept(old))
                previous.close()
            }
            now = 5_999L
            refreshes.tick(true) { error("Only one refresh can run on a live connection") }
            assertEquals(old, live.preferences.value)

            now = 6_000L
            refreshes.tick(true) { attempt ->
                assertNull(live.preferences.value)
                val replacement = checkNotNull(live.openForTest(grant, attempt))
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
    fun `the monitor expires a live snapshot while both refresh slots are stalled`() = runBlocking {
        var now = 0L
        val live = preferenceSync { now }
        val refreshes = CompanionRefreshes(
            CoroutineScope(coroutineContext + Dispatchers.Unconfined), live::currentConnection,
        ) { now }
        val grant = StatusGrant(10, "grant")
        val stale = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
        val firstReply = CompletableDeferred<Unit>()
        val secondReply = CompletableDeferred<Unit>()
        val lateAccepted = CompletableDeferred<Boolean>()
        val callbacks = BinderCallbacks()
        val endpoint = SimulatedEndpoint()
        val descriptor = SimulatedResource()

        try {
            refreshes.tick(true) { attempt ->
                checkNotNull(live.openForTest(grant, attempt))
                firstReply.await()
            }

            now = 6_000L
            lateinit var second: PrimaryPreferenceSync.Connection
            refreshes.tick(true) { attempt ->
                second = checkNotNull(live.open(
                    grant.token, grant, bridge(callbacks = callbacks), live.currentManagementGeneration(),
                    { endpoint }, attempt::tryBind,
                    selectWithGrant = { it() },
                ) { throw AssertionError("The monitor must not query the URI grant") })
                assertTrue(second.accept(stale))
            }
            val lookup = endpoint.publish(descriptor)

            now = 8_000L
            refreshes.tick(true) { attempt ->
                assertTrue(attempt.tryBind(second))
                secondReply.await()
                lateAccepted.complete(second.accept(stale))
            }
            now = 11_999L
            refreshes.tick(true) { error("Both refresh slots are occupied") }
            assertEquals(stale, live.preferences.value)

            now = 12_000L
            refreshes.tick(true) { error("Both refresh slots are occupied") }
            assertNull(live.preferences.value)
            assertReleased(endpoint, descriptor, lookup, callbacks)

            secondReply.complete(Unit)
            assertFalse(lateAccepted.await())
            assertNull(live.preferences.value)
            val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
            refreshes.tick(true) { attempt ->
                val replacement = checkNotNull(live.openForTest(grant, attempt))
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
            val live = preferenceSync { now }
            val refreshes = CompanionRefreshes(
                CoroutineScope(coroutineContext + Dispatchers.Unconfined), live::currentConnection,
            ) { now }
            val grant = StatusGrant(10, "grant")
            val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
            val blockedQuery = CompletableDeferred<Unit>()

            try {
                refreshes.tick(true) { attempt ->
                    blockedQuery.await()
                    live.openForTest(grant, attempt)?.let {
                        assertTrue(it.accept(preferences))
                    }
                }
                now = 5_999L
                refreshes.tick(true) { error("The first open is still within its deadline") }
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
        val live = preferenceSync { now }
        val refreshes = CompanionRefreshes(
            CoroutineScope(coroutineContext + Dispatchers.Unconfined), live::currentConnection,
        ) { now }
        val grant = StatusGrant(10, "grant")
        val firstQuery = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondQuery = CompletableDeferred<Unit>()

        try {
            refreshes.tick(true) { attempt ->
                firstQuery.await()
                assertNull(live.openForTest(grant, attempt))
            }
            now = 6_000L
            refreshes.tick(true) { attempt ->
                secondStarted.complete(Unit)
                secondQuery.await()
                assertNull(live.openForTest(grant, attempt))
            }
            assertTrue(secondStarted.isCompleted)
            now = 12_000L
            repeat(3) { refreshes.tick(true) { error("Both query slots are occupied") } }

            firstQuery.complete(Unit)
            val current = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
            lateinit var replacement: PrimaryPreferenceSync.Connection
            refreshes.tick(true) { attempt ->
                replacement = checkNotNull(live.openForTest(grant, attempt))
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a Provider query begun before management loss cannot replace the recovered connection`() = runTest {
        val live = preferenceSync { 0L }
        val grant = StatusGrant(10, "grant")
        val callbacks = BinderCallbacks()
        val remote = bridge(callbacks = callbacks)
        val queriedEndpoint = SimulatedEndpoint()
        val blockedQuery = CompletableDeferred<IPrimaryBridge>()
        val pendingOpen = launch(start = CoroutineStart.UNDISPATCHED) {
            val startedIn = live.currentManagementGeneration()
            val queried = blockedQuery.await()
            val connection = live.open(
                grant.token, grant, queried, startedIn, { queriedEndpoint }, canSelect = { true },
                selectWithGrant = { it() }, isGrantActive = { true },
            )
            assertNull(connection)
        }

        live.onManagementLost(backgroundScope)
        val recovered = live.connect(grant.token, grant, remote) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)
        assertTrue(recovered.accept(preferences))
        blockedQuery.complete(remote)
        pendingOpen.join()

        assertSame(recovered, live.liveConnection())
        assertSame(recovered, callbacks.recipients.single())
        assertEquals(preferences, live.preferences.value)
        assertEquals(1, queriedEndpoint.closes)
    }

    @Test
    fun `a candidate that expires after linking releases its endpoint and death registration`() {
        var now = 0L
        val live = preferenceSync { now }
        val callbacks = BinderCallbacks()
        val endpoint = SimulatedEndpoint()
        val attempt = CompanionRefreshes.Attempt { now }

        val expired = live.open(
            uri = "grant",
            grant = StatusGrant(10, "grant"),
            bridge = bridge(callbacks = callbacks),
            expectedManagementGeneration = live.currentManagementGeneration(),
            createEndpoint = { endpoint },
            canSelect = attempt::tryBind,
            selectWithGrant = { select ->
                assertEquals(1, callbacks.recipients.size)
                now = 6_000L
                select()
            },
            isGrantActive = { true },
        )

        assertNull(expired)
        assertNull(live.currentConnection())
        assertEquals(1, endpoint.closes)
        assertTrue(callbacks.recipients.isEmpty())
    }

    @Test
    fun `revocation clears the matching grant and prevents its in-flight sync from publishing`() {
        val live = preferenceSync { 0L }
        val callbacks = BinderCallbacks()
        val endpoint = SimulatedEndpoint()
        val remote = bridge(callbacks = callbacks)
        val connection = live.connect("current grant", StatusGrant(10, "current grant"), remote, endpoint) { true }
        val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
        assertTrue(connection.accept(preferences))
        val descriptor = SimulatedResource()
        val lookup = endpoint.publish(descriptor)

        live.revoke("previous grant")
        assertEquals(preferences, live.preferences.value)
        assertEquals(0, descriptor.closes)
        live.revoke("current grant")
        assertReleased(endpoint, descriptor, lookup, callbacks)
        assertFalse(connection.matchesVpnIntent(true))
        assertFalse(connection.matchesVpnIntent(false))
        assertNull(live.preferences.value)
        assertFalse(connection.accept(preferences))
        assertNull(live.preferences.value)
    }

    @Test
    fun `fresh reads send the synchronized connection's nonce and preserve its snapshot and deadline`() {
        var now = 0L
        val live = preferenceSync { now }
        val reads = mutableListOf<String?>()
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge { nonce ->
            reads += nonce
            longArrayOf(0, 1)
        }) { true }
        val published = SharedPrimaryPreferences(autoActivation = true, vpnWanted = false)

        assertNull(live.liveConnection())
        assertNull(connection.readPreferences())
        assertTrue(reads.isEmpty())
        assertTrue(connection.accept(published))
        now = 5_999L
        assertEquals(SharedPrimaryPreferences(false, true), live.liveConnection()?.readPreferences())
        assertEquals(listOf(connection.nonce), reads)
        assertEquals(published, live.preferences.value)

        now = 6_000L
        assertNull(connection.readPreferences())
        assertNull(live.preferences.value)
        assertEquals(listOf(connection.nonce), reads)
    }

    @Test
    fun `a valid or invalid read from the replaced connection leaves the replacement intact`() {
        for (values in listOf(longArrayOf(1, 0), longArrayOf(1, 2))) {
            val live = preferenceSync { 0L }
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
        val reads: List<(String?) -> LongArray?> = listOf(
            { longArrayOf(1, 2) },
            { longArrayOf() },
            { throw SecurityException("Grant revoked") },
        )
        for (read in reads) {
            val live = preferenceSync { 0L }
            val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
            val endpoint = SimulatedEndpoint()
            val callbacks = BinderCallbacks()
            val remote = bridge(read = read, callbacks = callbacks)
            val connection = live.connect("grant", StatusGrant(10, "grant"), remote, endpoint) { true }
            assertTrue(connection.accept(preferences))
            val descriptor = SimulatedResource()
            val lookup = endpoint.publish(descriptor)

            assertNull(connection.readPreferences())
            assertReleased(endpoint, descriptor, lookup, callbacks)
            assertNull(live.preferences.value)
            assertFalse(connection.matchesVpnIntent(true))
            assertFalse(connection.accept(preferences))
        }
    }

    @Test
    fun `the grant must be active before and after reading preferences`() {
        for (allowedBeforeRead in listOf(false, true)) {
            val live = preferenceSync { 0L }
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
        val live = preferenceSync { now }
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
        val live = preferenceSync { 0L }
        val requests = mutableListOf<String?>()
        val connection = live.connect("grant", StatusGrant(10, "grant"), bridge(openDock = {
            requests += it
            true
        })) { true }

        assertNull(live.liveConnection())
        assertFalse(connection.openDock())
        assertTrue(requests.isEmpty())

        val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        assertTrue(connection.acceptSync(PrimarySyncReply(preferences, CORE_STOPPED)))
        assertTrue(connection.openDock())
        assertEquals(listOf(connection.nonce), requests)
    }

    @Test
    fun `Dock refusal preserves the lease and a failed transaction closes it before a death callback`() {
        val failures = listOf(RemoteException(), SecurityException("Grant revoked"), DeadObjectException())
        for (failure in failures) {
            val live = preferenceSync { 0L }
            val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = true)
            val callbacks = BinderCallbacks()
            val endpoint = SimulatedEndpoint()
            val requests = mutableListOf<String?>()
            var alive = true
            val remote = bridge(isAlive = { alive }, callbacks = callbacks, openDock = { nonce ->
                requests += nonce
                if (requests.size == 1) {
                    false
                } else {
                    alive = failure !is DeadObjectException
                    throw failure
                }
            })
            val connection = live.connect("grant", StatusGrant(10, "grant"), remote, endpoint) { true }
            assertTrue(connection.accept(preferences))
            val descriptor = SimulatedResource()
            val lookup = endpoint.publish(descriptor)
            val delayedDeath = callbacks.recipients.single()

            assertFalse(connection.openDock())
            assertEquals(preferences, live.preferences.value)
            assertSame(connection, live.liveConnection())
            assertEquals(0, endpoint.closes)
            assertEquals(0, descriptor.closes)
            assertEquals(0, lookup.closes)
            assertSame(delayedDeath, callbacks.recipients.single())

            assertFalse(connection.openDock())
            assertNull(live.preferences.value)
            assertReleased(endpoint, descriptor, lookup, callbacks)
            alive = false
            delayedDeath.binderDied()
            assertReleased(endpoint, descriptor, lookup, callbacks)
            assertFalse(connection.openDock())
            assertEquals(listOf(connection.nonce, connection.nonce), requests)
        }
    }

    @Test
    fun `a live snapshot cannot authorize a settings link after local profile access is lost`() {
        val live = preferenceSync { 0L }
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
            val live = preferenceSync { now }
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
        val live = preferenceSync { 0L }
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

    @Test
    fun `a Dock receipt or failure belongs to the connection that sent the call`() {
        val failure = RemoteException()
        for (dispatched in listOf(false, true)) {
            val live = preferenceSync { 0L }
            val grant = StatusGrant(10, "grant")
            val preferences = SharedPrimaryPreferences(autoActivation = true, vpnWanted = true)
            val previousEndpoint = SimulatedEndpoint()
            val replacementEndpoint = SimulatedEndpoint()
            val replacementDescriptor = SimulatedResource()
            val callbacks = BinderCallbacks()
            val requests = mutableListOf<String?>()
            lateinit var replacement: PrimaryPreferenceSync.Connection
            lateinit var replacementLookup: SimulatedResource
            lateinit var sharedBridge: IPrimaryBridge
            sharedBridge = bridge(callbacks = callbacks, openDock = { nonce ->
                requests += nonce
                replacement = live.connect("grant", grant, sharedBridge, replacementEndpoint) { true }
                assertTrue(replacement.accept(preferences))
                replacementLookup = replacementEndpoint.publish(replacementDescriptor)
                if (!dispatched) throw failure
                true
            })
            val previous = live.connect("grant", grant, sharedBridge, previousEndpoint) { true }
            assertTrue(previous.accept(preferences.copy(autoActivation = false)))
            val previousDescriptor = SimulatedResource()
            val previousLookup = previousEndpoint.publish(previousDescriptor)

            assertEquals(dispatched, previous.openDock())
            assertEquals(listOf(previous.nonce), requests)
            assertSame(replacement, live.liveConnection())
            assertSame(replacement, callbacks.recipients.single())
            assertEquals(preferences, live.preferences.value)
            assertEquals(0, replacementEndpoint.closes)
            assertEquals(0, replacementDescriptor.closes)
            assertEquals(0, replacementLookup.closes)
            assertEquals(1, previousEndpoint.closes)
            assertEquals(1, previousDescriptor.closes)
            assertEquals(1, previousLookup.closes)
        }
    }

    private fun preferenceSync(now: () -> Long): PrimaryPreferenceSync =
        PrimaryPreferenceSync(now, accessibilityConnected = { false })

    private fun PrimaryPreferenceSync.connect(
        uri: String,
        grant: StatusGrant,
        bridge: IPrimaryBridge,
        endpoint: SimulatedEndpoint = SimulatedEndpoint(),
        isGrantActive: () -> Boolean,
    ): PrimaryPreferenceSync.Connection = checkNotNull(open(
        uri, grant, bridge, currentManagementGeneration(), { endpoint }, canSelect = { true },
        selectWithGrant = { select -> select() }, isGrantActive = isGrantActive,
    ))

    private fun PrimaryPreferenceSync.openForTest(grant: StatusGrant, attempt: CompanionRefreshes.Attempt) =
        open(
            grant.token, grant, bridge(), currentManagementGeneration(), { SimulatedEndpoint() },
            attempt::tryBind, selectWithGrant = { it() },
        ) { true }

    private fun PrimaryPreferenceSync.Connection.accept(preferences: SharedPrimaryPreferences): Boolean =
        acceptSync(PrimarySyncReply(preferences, CORE_READY))

    private fun bridge(
        isAlive: () -> Boolean = { true },
        callbacks: BinderCallbacks = BinderCallbacks(),
        openDock: (String?) -> Boolean = { throw AssertionError("Unexpected Dock request") },
        sync: (String?, ICompanionEndpoint?, Boolean) -> Bundle? = { _, _, _ -> error("Unexpected bridge sync") },
        read: (String?) -> LongArray? = { error("Unexpected preference read") },
    ): IPrimaryBridge {
        val binder = Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { _, method, args ->
            when (method.name) {
                "isBinderAlive" -> isAlive()
                "linkToDeath" -> {
                    check(callbacks.recipients.add(args[0] as IBinder.DeathRecipient))
                    null
                }
                "unlinkToDeath" -> callbacks.recipients.remove(args[0] as IBinder.DeathRecipient)
                else -> error("Unexpected Binder method ${method.name}")
            }
        } as IBinder
        return object : IPrimaryBridge {
            override fun asBinder(): IBinder = binder
            override fun readPreferences(nonce: String?): LongArray? = read(nonce)
            override fun sync(nonce: String?, companion: ICompanionEndpoint?, accessibilityConnected: Boolean): Bundle? =
                sync.invoke(nonce, companion, accessibilityConnected)
            override fun openDock(nonce: String?): Boolean = openDock.invoke(nonce)
        }
    }

    private class BinderCallbacks {
        val recipients = mutableSetOf<IBinder.DeathRecipient>()
    }

    private fun assertReleased(
        endpoint: SimulatedEndpoint,
        descriptor: SimulatedResource,
        lookup: SimulatedResource,
        callbacks: BinderCallbacks,
    ) {
        assertEquals(1, endpoint.closes)
        assertEquals(1, descriptor.closes)
        assertEquals(1, lookup.closes)
        assertTrue(callbacks.recipients.isEmpty())
    }

    private class SimulatedEndpoint(
        private val reverseBinder: ICompanionEndpoint? = null,
        private val onApplyCoreTun: () -> Unit = {},
    ) : PrimaryPreferenceSync.Endpoint {
        private val lease = PublishedTun<SimulatedResource, SimulatedResource>(::SimulatedResource, SimulatedResource::close)
        val coreTunReplies = mutableListOf<String>()
        var closes = 0
            private set

        fun publish(descriptor: SimulatedResource): SimulatedResource {
            assertTrue(lease.offer("offer", CORE_READY, 0L) { descriptor }.accepted)
            return checkNotNull(lease.publication?.ownerLookup())
        }

        override fun applyCoreTun(reply: PrimarySyncReply): Closeable? {
            onApplyCoreTun()
            coreTunReplies += reply.coreTun
            return null
        }

        override fun close() {
            closes++
            lease.withdraw()?.close()
        }

        override val callback: ICompanionEndpoint
            get() = checkNotNull(reverseBinder) { "Unexpected reverse Binder access" }
        override suspend fun offer(tun: ParcelFileDescriptor, token: String): Boolean = error("Unexpected TUN offer")
        override suspend fun withdraw(token: String): Unit = error("Unexpected TUN withdrawal")
        override fun isReady(): Boolean = error("Unexpected backhaul readiness check")
        override fun forwarderAttached(): Boolean = error("Unexpected attachment check")
    }

    private class SimulatedResource : Closeable {
        var closes = 0
            private set

        override fun close() {
            closes++
        }
    }
}
