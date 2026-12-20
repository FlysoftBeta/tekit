package app.tekit.sharing

import android.database.MatrixCursor
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Test

class StatusSnapshotTest {
    private val bridge = object : IPrimaryBridge.Stub() {
        override fun readPreferences(): LongArray = longArrayOf(0, 1)
        override fun sync(nonce: String?, companion: ICompanionEndpoint?): Bundle? = null
        override fun openDock(nonce: String?): Boolean = false
    }

    @Test
    fun readyHandoffSuppliesTheBridgeFromAnEmptyCursor() {
        val handedOff = checkNotNull(cursor(bridge).use(::readPrimaryBridge))
        assertSame(bridge, handedOff)
        assertArrayEquals(longArrayOf(0, 1), handedOff.readPreferences())
    }

    @Test
    fun unavailableHandoffSuppliesNoBridge() {
        cursor(null).use { assertNull(readPrimaryBridge(it)) }
    }

    @Test
    fun anotherBinderCannotBeUsedAsThePrimaryBridge() {
        cursor(Binder()).use { assertNull(readPrimaryBridge(it)) }
    }

    @Test
    fun aDataCursorCannotHandOffTheBridge() {
        MatrixCursor(arrayOf("data"), 1).apply {
            addRow(arrayOf(1))
            setExtras(Bundle().apply { putBinder(STATUS_READER, bridge) })
        }.use { assertNull(readPrimaryBridge(it)) }
    }

    private fun cursor(binder: IBinder?): MatrixCursor = MatrixCursor(emptyArray(), 0).apply {
        if (binder != null) setExtras(Bundle().apply { putBinder(STATUS_READER, binder) })
    }
}
