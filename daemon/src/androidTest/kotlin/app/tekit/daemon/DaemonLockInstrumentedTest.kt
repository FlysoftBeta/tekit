package app.tekit.daemon

import android.net.LocalServerSocket
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class DaemonLockInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(10)

    @Test
    fun occupiedLockIsProbedAndRequestedToYieldOnce() {
        assumeTrue(
            "Requires the Android 9 x86_64 emulator",
            Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                Build.HARDWARE == "ranchu" && "x86_64" in Build.SUPPORTED_ABIS,
        )
        assertTrue("Requires an application UID", Process.myUid() >= 10_000)

        LocalServerSocket(Endpoints.INSTANCE_LOCK_NAME).use { holder ->
            assertNull(DaemonLock.acquire())
            assertOnlyQueuedPeer(holder)

            assertThrows(IllegalStateException::class.java) { DaemonLock.takeOver(250L) }
            assertOnlyQueuedPeer(holder, 0x59)
        }
    }

    private fun assertOnlyQueuedPeer(holder: LocalServerSocket, vararg expectedBytes: Int) {
        val listener = StructPollfd().apply {
            fd = holder.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        val descriptors = arrayOf(listener)
        assertEquals("Expected a queued lock connection", 1, Os.poll(descriptors, 0))
        assertEquals(OsConstants.POLLIN.toShort(), listener.revents)
        holder.accept().use { peer ->
            peer.soTimeout = 1_000
            val input = peer.inputStream
            for (expectedByte in expectedBytes) {
                assertEquals(expectedByte, input.read())
            }
            assertEquals(-1, input.read())
        }
        assertEquals("Unexpected extra lock connection", 0, Os.poll(descriptors, 0))
    }
}
