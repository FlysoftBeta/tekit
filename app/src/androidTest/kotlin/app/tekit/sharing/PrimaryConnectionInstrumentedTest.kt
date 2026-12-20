package app.tekit.sharing

import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PrimaryConnectionInstrumentedTest {
    @Test
    fun expiredPreparedIntentCannotBeDispatchedByTheResumedWindow() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            withTimeout(5_000) {
                val finished = mutableListOf<Pair<String, Boolean>>()
                var now = 1_000L
                val request = StatusPairingLaunch("original", Intent("app.tekit.test.CONNECT"), now + PAIRING_WINDOW_MS)
                val model = PrimaryConnectionViewModel(
                    prepare = { request },
                    isSharing = { error("An expired request cannot use a different connection") },
                    finishAuthorization = { token, accepted ->
                        finished.add(token to accepted)
                        false
                    },
                    nowMs = { now },
                )
                try {
                    model.begin(allowExistingConnection = true)
                    val ready = model.state.filterIsInstance<PrimaryConnectionState.Ready>().first()
                    now = request.deadlineMs
                    model.launch(ready) { _, _ -> error("Expired Intent was dispatched") }
                    val result = model.state.filterIsInstance<PrimaryConnectionState.Completed>().first()
                    assertEquals(PrimaryConnectionOutcome.Expired, result.outcome)
                    assertEquals(listOf("original" to false), finished)
                } finally {
                    model.close()
                }
            }
        }
    }

    @Test
    fun onlyOneWindowCanDispatchThePreparedIntent() = runBlocking {
        withTimeout(5_000) {
            withContext(Dispatchers.Main.immediate) {
                val intent = Intent("app.tekit.test.CONNECT")
                val finished = mutableListOf<Pair<String, Boolean>>()
                val model = PrimaryConnectionViewModel(
                    prepare = { StatusPairingLaunch("original", intent) },
                    isSharing = { error("A prepared request must verify its own grant") },
                    finishAuthorization = { token, accepted ->
                        finished.add(token to accepted)
                        accepted
                    },
                )
                try {
                    model.restore(0, null, closeWithoutReceipt = false)
                    model.begin(allowExistingConnection = true)
                    val request = model.state.filterIsInstance<PrimaryConnectionState.Ready>().first()
                    model.restore(0, null, closeWithoutReceipt = true)
                    model.launch(request) { actual, code ->
                        assertSame(intent, actual)
                        assertEquals(StatusPairingReceipt(code, "original"), model.receipt)
                    }
                    model.launch(request) { _, _ -> error("A second window dispatched the same Intent") }
                    model.receiveResult(checkNotNull(model.receipt).requestCode, accepted = true)
                    val result = model.state.filterIsInstance<PrimaryConnectionState.Completed>().first()
                    assertEquals(PrimaryConnectionOutcome.Shared, result.outcome)
                    assertEquals(listOf("original" to true), finished)
                } finally {
                    model.close()
                }
            }
        }
    }
}
