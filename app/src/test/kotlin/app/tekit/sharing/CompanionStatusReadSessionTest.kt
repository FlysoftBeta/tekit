package app.tekit.sharing

import app.tekit.state.SharedPrimaryPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CompanionStatusReadSessionTest {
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

        session.reader.refresh { CompanionStatusView.Unavailable }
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
            assertEquals(ready(false, false), session.poll("first") { throw AssertionError("Expected the existing Binder") })
        }
    }

    @Test
    fun `an invalidation during a read discards its reply and the immediate reread uses the existing Binder`() {
        CompanionStatusReadSession().use { session ->
            lateinit var notifyChange: () -> Unit
            var vpnWanted = false
            val snapshot = PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) {
                val reply = longArrayOf(1, if (vpnWanted) 1 else 0)
                if (!vpnWanted) {
                    vpnWanted = true
                    notifyChange()
                }
                reply
            }
            assertEquals(ready(true, false), session.takeDisplayableView(session.poll("first") { snapshot }))
            session.updateObservation { _, invalidate ->
                notifyChange = invalidate
                AutoCloseable {}
            }

            fun readExisting() = session.poll("first") { throw AssertionError("Expected the existing Binder") }

            val invalidated = readExisting()
            assertEquals(ready(true, false), invalidated)
            assertNull(session.takeDisplayableView(invalidated))
            assertEquals(ready(true, true), session.takeDisplayableView(readExisting()))
        }
    }

    private fun CompanionStatusReadSession.poll(uri: String, query: () -> PrimaryStatusSnapshot?) = reader.refresh {
        reader.read(uri, query)?.let { CompanionStatusView.Ready(it) } ?: CompanionStatusView.Unavailable
    }

    private fun ready(autoActivation: Boolean, vpnWanted: Boolean) =
        CompanionStatusView.Ready(SharedPrimaryPreferences(autoActivation, vpnWanted))
}
