package app.tekit.sharing

import android.database.MatrixCursor
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import app.tekit.state.SharedPrimaryPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StatusSnapshotTest {
    private val reader = object : IPrimaryStatusReader.Stub() {
        override fun readPreferences(): LongArray = longArrayOf(0, 1)
    }

    @Test
    fun emptyCursorWithReaderIsUnavailable() {
        cursor().use { assertNull(decodePrimaryStatusSnapshot(it)) }
    }

    @Test
    fun malformedRowsAreUnavailable() {
        cursor(arrayOf<Any>("1", 0)).use { assertNull(decodePrimaryStatusSnapshot(it)) }
        cursor(arrayOf(1, 2)).use { assertNull(decodePrimaryStatusSnapshot(it)) }
        cursor(arrayOf(1, 0), arrayOf(0, 1)).use { assertNull(decodePrimaryStatusSnapshot(it)) }
        cursor(arrayOf(1, 0), columns = STATUS_COLUMNS.reversedArray()).use {
            assertNull(decodePrimaryStatusSnapshot(it))
        }
    }

    @Test
    fun snapshotRequiresPrimaryReader() {
        cursor(arrayOf(1, 0), binder = null).use { assertNull(decodePrimaryStatusSnapshot(it)) }
        cursor(arrayOf(1, 0), binder = Binder()).use { assertNull(decodePrimaryStatusSnapshot(it)) }
    }

    @Test
    fun validRowsSupplyPreferencesAndReader() {
        val snapshot = checkNotNull(cursor(arrayOf(0, 0)).use(::decodePrimaryStatusSnapshot))
        assertEquals(SharedPrimaryPreferences(false, false), snapshot.preferences)
        assertArrayEquals(longArrayOf(0, 1), snapshot.readPreferences())
        cursor(arrayOf(1, 0)).use {
            assertEquals(SharedPrimaryPreferences(true, false), decodePrimaryStatusSnapshot(it)?.preferences)
        }
    }

    private fun cursor(
        vararg rows: Array<out Any?>,
        columns: Array<String> = STATUS_COLUMNS,
        binder: IBinder? = reader,
    ): MatrixCursor = MatrixCursor(columns).apply {
        rows.forEach { addRow(it) }
        setExtras(Bundle().apply { putBinder(STATUS_READER, binder) })
    }
}
