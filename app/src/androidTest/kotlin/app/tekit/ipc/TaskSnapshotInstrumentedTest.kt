package app.tekit.ipc

import android.os.ParcelFileDescriptor
import android.system.Os
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.RpcError
import java.io.Closeable
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskSnapshotInstrumentedTest {
    @Test
    fun successfulReplyTransfersTheReadableDescriptorToTheCaller() = withPipe { source, sink ->
        assertEquals(1, Os.write(sink.fileDescriptor, byteArrayOf(42), 0, 1))
        sink.close()

        SnapshotClient(source) { successFrame }.use { client ->
            val descriptor = checkNotNull(client.open())
            assertSame(source, descriptor)
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                assertEquals(42, input.read())
            }
            assertFalse(source.fileDescriptor.valid())
        }
    }

    @Test
    fun invalidAndFailureFramesCloseTheReturnedDescriptor() {
        val failure = FrameCodec.encode(Frame.Failure(0, RpcError(ErrorCode.NOT_FOUND, "No snapshot")))
        for (frame in listOf(null, "{", failure)) {
            withPipe { source, _ ->
                SnapshotClient(source) { frame }.use { client ->
                    assertNull("Unexpected snapshot for frame $frame", client.open())
                    assertFalse("Descriptor left open for frame $frame", source.fileDescriptor.valid())
                }
            }
        }
    }

    @Test
    fun replyFromASupersededAttachmentClosesTheReturnedDescriptor() = withPipe { source, _ ->
        SnapshotClient(source) {
            reattach()
            successFrame
        }.use { client ->
            assertNull(client.open())
            assertFalse(source.fileDescriptor.valid())
        }
    }

    @Test
    fun lateReplyClosesTheReturnedDescriptorAfterCallerInterruption() = withPipe { source, _ ->
        val requestEntered = CountDownLatch(1)
        val releaseReply = CountDownLatch(1)
        SnapshotClient(source) {
            requestEntered.countDown()
            check(releaseReply.await(WAIT_SECONDS, SECONDS)) { "Snapshot reply was never released" }
            successFrame
        }.use { client ->
            val result = FutureTask {
                val descriptor = client.open()
                descriptor to Thread.currentThread().isInterrupted
            }
            val caller = Thread(result, "snapshot-test-caller")
            caller.start()
            try {
                assertTrue(
                    "Snapshot call never entered the fake daemon",
                    requestEntered.await(WAIT_SECONDS, SECONDS),
                )
                caller.interrupt()
                val (descriptor, interrupted) = result.get(WAIT_SECONDS, SECONDS)
                assertNull(descriptor)
                assertTrue("The snapshot caller lost its interrupt status", interrupted)
            } finally {
                releaseReply.countDown()
                caller.interrupt()
                caller.join(SECONDS.toMillis(WAIT_SECONDS))
                assertFalse("Snapshot caller did not stop", caller.isAlive)
            }
        }
        assertFalse("Late snapshot descriptor left open", source.fileDescriptor.valid())
    }

    private fun withPipe(test: (ParcelFileDescriptor, ParcelFileDescriptor) -> Unit) {
        val (source, sink) = ParcelFileDescriptor.createPipe()
        source.use { sink.use { test(source, sink) } }
    }

    private class SnapshotClient(
        descriptor: ParcelFileDescriptor,
        respond: SnapshotClient.() -> String?,
    ) : Closeable {
        private val daemon = Proxy.newProxyInstance(
            IDaemonService::class.java.classLoader,
            arrayOf(IDaemonService::class.java),
        ) { _, method, args ->
            check(method.name == "openTaskSnapshot") { "Unexpected daemon call ${method.name}" }
            val frame = respond()
            @Suppress("UNCHECKED_CAST")
            val snapshot = args[1] as Array<ParcelFileDescriptor?>
            snapshot[0] = descriptor
            frame
        } as IDaemonService
        private val attachment = AtomicReference(DaemonRegistry.Attachment(daemon, GENERATION))
        private val client = DaemonClient(attachment::get, attachment::get)

        fun open(): ParcelFileDescriptor? = client.openTaskSnapshot(TASK_ID, GENERATION)

        fun reattach() {
            attachment.set(DaemonRegistry.Attachment(daemon, GENERATION + 1))
        }

        override fun close() {
            // The app owns its executor for the process lifetime. Join the fixture's worker here.
            val executor = DaemonClient::class.java.getDeclaredMethod("getSnapshotExecutor")
                .apply { isAccessible = true }
                .invoke(client) as ExecutorService
            executor.shutdown()
            try {
                assertTrue("Snapshot worker did not stop", executor.awaitTermination(WAIT_SECONDS, SECONDS))
            } finally {
                if (!executor.isTerminated) executor.shutdownNow()
            }
        }
    }

    private companion object {
        const val TASK_ID = 42
        const val GENERATION = 1L
        const val WAIT_SECONDS = 5L
        val successFrame = FrameCodec.encode(Frame.Response(0, JsonNull))
    }
}
