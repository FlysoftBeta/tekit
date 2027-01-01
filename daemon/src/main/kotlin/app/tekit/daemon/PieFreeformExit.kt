package app.tekit.daemon

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pie posts the native resize requests and virtual display stop callbacks to DisplayThread. */
internal object PieFreeformExit {
    fun quiesce(displayManager: DisplayManager, clearBounds: () -> Unit, ready: () -> Boolean) {
        val callbacks = HandlerThread("tekit-freeform-exit").apply { start() }
        try {
            val handler = Handler(callbacks.looper)
            repeat(MAX_ATTEMPTS) {
                awaitDisplayFence(displayManager, handler, clearBounds)
                // TaskPositioningController work can post the initial resize behind the first fence.
                awaitDisplayFence(displayManager, handler)
                if (ready()) return
            }
            error("WindowManager reapplied explicit task bounds")
        } finally {
            callbacks.quitSafely()
        }
    }

    private fun awaitDisplayFence(displayManager: DisplayManager, handler: Handler, beforeRelease: () -> Unit = {}) {
        val stopped = CountDownLatch(1)
        val display = checkNotNull(displayManager.createVirtualDisplay(
            "Tekit freeform exit", 1, 1, 160, null,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            object : VirtualDisplay.Callback() {
                override fun onStopped() = stopped.countDown()
            },
            handler,
        )) { "Could not create the display queue fence" }
        try {
            beforeRelease()
        } finally {
            display.release()
        }
        check(stopped.await(FENCE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "Display queue fence timed out" }
    }

    fun nativeDragIdle(window: IBinder): Boolean =
        readNativeDragIdle(dumpWindowManager(window, arrayOf("-a", "windows")).decodeToString())

    // TaskPositioner holds a rotation pause from window registration through input cleanup.
    // Other native drags can also hold a pause, so a positive count blocks the transition.
    internal fun readNativeDragIdle(dump: String): Boolean {
        val count = rotationPauseCount.findAll(dump).singleOrNull()?.groupValues?.get(1)?.toIntOrNull()
        return checkNotNull(count) { "WindowManager did not report a valid rotation pause count" } == 0
    }

    fun fillsParent(window: IBinder, displayId: Int, stackId: Int, taskId: Int): Boolean =
        readFillsParent(dumpWindowManager(window, arrayOf("--proto")), displayId, stackId, taskId)

    fun stackFillsParent(window: IBinder, displayId: Int, stackId: Int): Boolean =
        readStackFillsParent(dumpWindowManager(window, arrayOf("--proto")), displayId, stackId)

    private fun dumpWindowManager(window: IBinder, args: Array<String>): ByteArray {
        val (read, write) = ParcelFileDescriptor.createPipe()
        read.use {
            write.use { window.dumpAsync(it.fileDescriptor, args) }
            val fd = read.fileDescriptor
            val poll = StructPollfd().apply {
                this.fd = fd
                events = OsConstants.POLLIN.toShort()
            }
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val deadline = SystemClock.uptimeMillis() + DUMP_TIMEOUT_MS
            while (true) {
                val remaining = deadline - SystemClock.uptimeMillis()
                check(remaining > 0 && Os.poll(arrayOf(poll), remaining.toInt()) > 0) {
                    "WindowManager state dump timed out"
                }
                val size = Os.read(fd, buffer, 0, buffer.size)
                if (size <= 0) break
                check(output.size() + size <= MAX_DUMP_BYTES) { "WindowManager state dump exceeded its size limit" }
                output.write(buffer, 0, size)
            }
            return output.toByteArray()
        }
    }

    // Pie's windowmanagerservice.proto. TaskProto.fills_parent is Task.matchParentBounds().
    internal fun readFillsParent(dump: ByteArray, displayId: Int, stackId: Int, taskId: Int): Boolean {
        val task = stack(dump, displayId, stackId).messages(3).single { it.number(2) == taskId.toLong() }
        return task.number(4, default = 0) == 1L
    }

    internal fun readStackFillsParent(dump: ByteArray, displayId: Int, stackId: Int): Boolean =
        stack(dump, displayId, stackId).number(4, default = 0) == 1L

    private fun stack(dump: ByteArray, displayId: Int, stackId: Int): ProtoMessage {
        val root = ProtoMessage(ByteBuffer.wrap(dump)).messages(2).single()
        val display = root.messages(2).single { it.number(2, default = 0) == displayId.toLong() }
        return display.messages(3).single { it.number(2) == stackId.toLong() }
    }

    private class ProtoMessage(private val source: ByteBuffer) {
        fun messages(field: Int): Sequence<ProtoMessage> = fields(field).map {
            ProtoMessage(checkNotNull(it as? ByteBuffer))
        }

        fun number(field: Int, default: Long? = null): Long? {
            val value = fields(field).singleOrNull() ?: return default
            return checkNotNull(value as? Long)
        }

        private fun fields(field: Int): Sequence<Any> = sequence {
            val buffer = source.asReadOnlyBuffer()
            while (buffer.hasRemaining()) {
                val tag = buffer.varint()
                val matches = tag ushr 3 == field.toLong()
                when ((tag and 7).toInt()) {
                    0 -> buffer.varint().let { if (matches) yield(it) }
                    1 -> buffer.position(buffer.position() + 8)
                    2 -> {
                        val length = buffer.varint()
                        check(length in 0..buffer.remaining().toLong()) { "Truncated WindowManager task dump" }
                        val start = buffer.position()
                        if (matches) yield(buffer.slice().apply { limit(length.toInt()) })
                        buffer.position(start + length.toInt())
                    }
                    5 -> buffer.position(buffer.position() + 4)
                    else -> error("Unknown field encoding in WindowManager task dump")
                }
            }
        }

        private fun ByteBuffer.varint(): Long {
            var value = 0L
            for (shift in 0..63 step 7) {
                val byte = get().toInt() and 0xff
                value = value or ((byte and 0x7f).toLong() shl shift)
                if (byte < 0x80) return value
            }
            error("Invalid integer in WindowManager task dump")
        }
    }

    private const val MAX_ATTEMPTS = 3
    private const val FENCE_TIMEOUT_MS = 2_000L
    private const val DUMP_TIMEOUT_MS = 1_000L
    private const val MAX_DUMP_BYTES = 2 * 1024 * 1024
    private val rotationPauseCount = Regex("""(?m)^[ \t]*mDeferredRotationPauseCount=([0-9]+)[ \t]*\r?$""")
}
