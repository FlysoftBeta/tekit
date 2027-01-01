package app.tekit.client

import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.DevicePolicyUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DevicePolicyUpdatesTest {
    @Test
    fun aQueuedSendReadsTheLatestSavedPolicyAfterTakingTheLock() = runBlocking {
        val policy = DevicePolicy(false, false, false, false, emptyList())
        val original = DevicePolicyUpdate(policy, autoStopOemComponents = true)
        val firstEdit = original.copy(policy = policy.copy(alwaysRunApps = listOf("example.first")))
        val latestEdit = original.copy(autoStopOemComponents = false)
        var saved = original
        val updates = DevicePolicyUpdates { saved }
        val sent = mutableListOf<DevicePolicyUpdate>()
        val releaseWire = CompletableDeferred<Unit>()
        val handshake = launch(start = CoroutineStart.UNDISPATCHED) {
            updates.withLatestPolicy {
                sent += it
                releaseWire.await()
            }
        }

        saved = firstEdit
        val queued = launch(start = CoroutineStart.UNDISPATCHED) { updates.withLatestPolicy { sent += it } }
        saved = latestEdit
        val latest = launch(start = CoroutineStart.UNDISPATCHED) { updates.withLatestPolicy { sent += it } }
        releaseWire.complete(Unit)

        handshake.join()
        queued.join()
        latest.join()
        assertEquals(listOf(original, latestEdit, latestEdit), sent)
    }
}
