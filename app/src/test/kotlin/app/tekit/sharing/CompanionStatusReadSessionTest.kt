package app.tekit.sharing

import app.tekit.state.SharedPrimaryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CompanionStatusReadSessionTest {
    @Test
    fun `a session reads the initial snapshot and reuses its reader for the same URI`() {
        val session = CompanionStatusReadSession()
        var queries = 0
        var binderReads = 0
        fun query(): PrimaryStatusSnapshot {
            queries++
            return PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) {
                binderReads++
                longArrayOf(0, 1)
            }
        }

        assertEquals(ready(true, false), session.poll("first", ::query))
        assertEquals(0, binderReads)
        assertEquals(ready(false, true), session.poll("first", ::query))
        assertEquals(1, binderReads)
        assertEquals(1, queries)

        assertEquals(ready(true, false), session.poll("replacement", ::query))
        assertEquals(2, queries)
        assertEquals(1, binderReads)
    }

    @Test
    fun `a read rejected by the final grant check drops its reader`() {
        val session = CompanionStatusReadSession()
        val snapshot = PrimaryStatusSnapshot(SharedPrimaryPreferences(true, true)) { longArrayOf(0, 0) }
        assertEquals(ready(true, true), session.poll("first") { snapshot })

        assertEquals(CompanionStatusView.Unavailable, session.refresh {
            assertEquals(SharedPrimaryPreferences(false, false), session.read("first") { error("Unexpected query") })
            CompanionStatusView.Unavailable
        })

        assertEquals(ready(true, true), session.poll("first") { snapshot })
    }

    @Test
    fun `a failed or canceled read drops its reader and propagates its exception`() {
        val session = CompanionStatusReadSession()
        val failures = listOf(SecurityException("Revoked"), CancellationException("Paused"))
        for (failure in failures) {
            assertEquals(ready(true, true), session.poll("first") {
                PrimaryStatusSnapshot(SharedPrimaryPreferences(true, true)) { throw failure }
            })
            assertThrows(failure.javaClass) { session.poll("first") { error("Unexpected query") } }
        }

        assertEquals(ready(false, true), session.poll("first") {
            PrimaryStatusSnapshot(SharedPrimaryPreferences(false, true)) { longArrayOf(0, 1) }
        })
    }

    @Test
    fun `unavailable or malformed Binder values drop the reader`() {
        val session = CompanionStatusReadSession()
        val invalidValues = listOf(null, longArrayOf(), longArrayOf(1), longArrayOf(0, 1, 0), longArrayOf(1, 2))
        for (values in invalidValues) {
            assertEquals(ready(true, false), session.poll("first") {
                PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) { values }
            })
            assertEquals(CompanionStatusView.Unavailable, session.poll("first") { error("Unexpected query") })
        }

        assertEquals(ready(false, false), session.poll("first") {
            PrimaryStatusSnapshot(SharedPrimaryPreferences(false, false)) { longArrayOf(0, 0) }
        })
    }

    @Test
    fun `an empty initial snapshot is unavailable and can be retried`() {
        val session = CompanionStatusReadSession()

        assertEquals(CompanionStatusView.Unavailable, session.poll("first") {
            PrimaryStatusSnapshot(null) { error("Reader from the empty snapshot was retained") }
        })
        assertEquals(ready(true, false), session.poll("first") {
            PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) { longArrayOf(1, 0) }
        })
    }

    @Test
    fun `observation follows the authenticated URI and closes when the read session ends`() {
        val session = CompanionStatusReadSession()
        val registered = mutableListOf<String>()
        val unregistered = mutableListOf<String>()
        val snapshot = PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) { longArrayOf(1, 0) }
        val register: (String, () -> Unit) -> AutoCloseable = { uri, _ ->
            registered += uri
            AutoCloseable { unregistered += uri }
        }

        session.updateObservation(register)
        assertEquals(emptyList<String>(), registered)

        session.poll("first") { snapshot }
        session.updateObservation(register)
        session.updateObservation(register)
        assertEquals(listOf("first"), registered)

        session.poll("replacement") { snapshot }
        session.updateObservation(register)
        assertEquals(listOf("first", "replacement"), registered)
        assertEquals(listOf("first"), unregistered)

        session.refresh { CompanionStatusView.Unavailable }
        session.updateObservation(register)
        assertEquals(registered, unregistered)

        session.poll("replacement") { snapshot }
        session.updateObservation(register)
        session.close()
        session.close()
        assertEquals(listOf("first", "replacement", "replacement"), registered)
        assertEquals(registered, unregistered)
    }

    @Test
    fun `a change received between reads wakes the same authenticated session before the fallback`() = runBlocking {
        CompanionStatusReadSession().use { session ->
            val snapshot = PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) { longArrayOf(0, 0) }
            assertEquals(ready(true, false), session.poll("first") { snapshot })
            lateinit var notifyChange: () -> Unit
            session.updateObservation { _, invalidate ->
                notifyChange = invalidate
                AutoCloseable {}
            }
            notifyChange()
            withTimeout(5_000) { session.awaitRefresh(60_000) }
            assertEquals(ready(false, false), session.poll("first") { error("Expected the existing Binder") })
        }
    }

    private fun CompanionStatusReadSession.poll(uri: String, query: () -> PrimaryStatusSnapshot?) = refresh {
        read(uri, query)?.let { CompanionStatusView.Ready(it) } ?: CompanionStatusView.Unavailable
    }

    private fun ready(autoActivation: Boolean, vpnWanted: Boolean) =
        CompanionStatusView.Ready(SharedPrimaryPreferences(autoActivation, vpnWanted))
}
