package app.tekit.sharing

import android.os.DeadObjectException
import app.tekit.state.SharedPrimaryPreferences
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CompanionStatusReaderTest {
    @Test
    fun `one query supplies the first snapshot and each same-grant read gets fresh preferences`() {
        val reader = CompanionStatusReader()
        var queries = 0
        var binderReads = 0
        fun query(): PrimaryStatusSnapshot {
            queries++
            return PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) {
                binderReads++
                if (binderReads == 1) longArrayOf(0, 1) else longArrayOf(1, 1)
            }
        }

        assertEquals(ready(true, false), reader.poll("first", ::query))
        assertEquals(0, binderReads)
        assertEquals(ready(false, true), reader.poll("first", ::query))
        assertEquals(ready(true, true), reader.poll("first", ::query))
        assertEquals(2, binderReads)
        assertEquals(1, queries)
    }

    @Test
    fun `a changed grant uses a new reader and a failed replacement clears the connection`() {
        val reader = CompanionStatusReader()
        val snapshot = PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) {
            throw AssertionError("The previous grant's Binder was called")
        }
        val replacement = PrimaryStatusSnapshot(SharedPrimaryPreferences(false, true)) { longArrayOf(0, 0) }

        assertEquals(ready(true, false), reader.poll("first") { snapshot })
        assertEquals(CompanionStatusView.Unavailable, reader.poll("replacement") { null })
        assertNull(reader.uri)

        assertEquals(ready(false, true), reader.poll("replacement") { replacement })
        assertEquals("replacement", reader.uri)
        assertEquals(ready(false, false), reader.poll("replacement") { throw AssertionError("Unexpected query") })
    }

    @Test
    fun `a revoked grant blocks refresh and a rejected final check discards the value just read`() {
        val reader = CompanionStatusReader()
        val snapshot = PrimaryStatusSnapshot(SharedPrimaryPreferences(true, true)) { longArrayOf(0, 0) }
        assertEquals(ready(true, true), reader.poll("first") { snapshot })
        assertEquals(CompanionStatusView.Unpaired, reader.refresh { CompanionStatusView.Unpaired })
        assertNull(reader.uri)

        assertEquals(ready(true, true), reader.poll("first") { snapshot })
        assertEquals(CompanionStatusView.Unavailable, reader.refresh {
            assertEquals(SharedPrimaryPreferences(false, false), reader.read("first") { throw AssertionError("Unexpected query") })
            CompanionStatusView.Unavailable
        })
        assertNull(reader.uri)
        assertEquals(ready(true, true), reader.poll("first") { snapshot })
    }

    @Test
    fun `a dead endpoint is reacquired once during the same authorized read`() {
        val reader = CompanionStatusReader()
        val dead = PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) { throw DeadObjectException() }
        assertEquals(ready(true, false), reader.poll("grant") { dead })
        var queries = 0
        assertEquals(ready(false, true), reader.poll("grant") {
            queries++
            PrimaryStatusSnapshot(SharedPrimaryPreferences(false, true)) { longArrayOf(0, 0) }
        })
        assertEquals(1, queries)
        assertEquals(ready(false, false), reader.poll("grant") { throw AssertionError("Unexpected query") })
        assertEquals(ready(true, false), reader.poll("another") { dead })
        assertEquals(CompanionStatusView.Unavailable, reader.poll("another") {
            queries++
            null
        })
        assertEquals(2, queries)
        assertNull(reader.uri)
    }

    @Test
    fun `a Binder denial or cancellation clears the connection before the next refresh`() {
        val reader = CompanionStatusReader()
        assertEquals(ready(true, true), reader.poll("first") {
            PrimaryStatusSnapshot(SharedPrimaryPreferences(true, true)) { throw SecurityException("Revoked") }
        })
        assertEquals(CompanionStatusView.Unavailable, reader.poll("first") { throw AssertionError("Unexpected query") })
        assertNull(reader.uri)

        assertEquals(ready(false, true), reader.poll("first") {
            PrimaryStatusSnapshot(SharedPrimaryPreferences(false, true)) { throw CancellationException("Paused") }
        })
        assertThrows(CancellationException::class.java) { reader.poll("first") { throw AssertionError("Unexpected query") } }
        assertNull(reader.uri)

        assertEquals(ready(false, false), reader.poll("first") {
            PrimaryStatusSnapshot(SharedPrimaryPreferences(false, false)) { longArrayOf(0, 0) }
        })
    }

    @Test
    fun `unavailable or malformed Binder values have no fallback to the initial snapshot`() {
        val reader = CompanionStatusReader()
        val invalidValues = listOf(null, longArrayOf(), longArrayOf(1), longArrayOf(0, 1, 0), longArrayOf(1, 2))
        for (values in invalidValues) {
            assertEquals(ready(true, false), reader.poll("first") {
                PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) { values }
            })
            assertEquals(CompanionStatusView.Unavailable, reader.poll("first") { throw AssertionError("Unexpected query") })
            assertNull(reader.uri)
        }
    }

    @Test
    fun `an empty initial snapshot is unavailable and can be retried`() {
        val reader = CompanionStatusReader()
        assertEquals(CompanionStatusView.Unavailable, reader.poll("first") {
            PrimaryStatusSnapshot(null) { throw AssertionError("Reader from the empty snapshot was retained") }
        })
        assertEquals(ready(true, false), reader.poll("first") {
            PrimaryStatusSnapshot(SharedPrimaryPreferences(true, false)) { longArrayOf(1, 0) }
        })
    }

    private fun CompanionStatusReader.poll(uri: String, query: () -> PrimaryStatusSnapshot?) = refresh {
        read(uri, query)?.let { CompanionStatusView.Ready(it) } ?: CompanionStatusView.Unavailable
    }

    private fun ready(autoActivation: Boolean, vpnWanted: Boolean) =
        CompanionStatusView.Ready(SharedPrimaryPreferences(autoActivation, vpnWanted))
}
