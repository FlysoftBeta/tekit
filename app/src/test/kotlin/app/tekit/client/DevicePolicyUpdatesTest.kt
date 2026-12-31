package app.tekit.client

import app.tekit.protocol.DevicePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DevicePolicyUpdatesTest {
    @Test
    fun aQueuedSendReadsTheLatestSavedPolicyAfterTakingTheLock() = runBlocking {
        val original = DevicePolicy(false, false, false, false, emptyList())
        val firstEdit = original.copy(alwaysRunApps = listOf("example.first"))
        val latestEdit = original.copy(alwaysRunApps = listOf("example.latest"))
        var saved = original
        val updates = DevicePolicyUpdates { saved }
        val sent = mutableListOf<DevicePolicy>()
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
