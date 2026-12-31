package app.tekit.daemon

import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A read-only evdev client. Each opened node has its own event queue. */
internal class ActionKeyInput {
    fun listen(
        isClosed: () -> Boolean,
        onStarted: (List<String>) -> Unit,
        onKey: (ActionKeyEvent) -> Unit,
        onStopped: () -> Unit,
    ) {
        val nodes = discoverDevices()
        val devices = mutableListOf<StructPollfd>()
        try {
            for (node in nodes) {
                if (isClosed()) return
                val fd = try {
                    Os.open(node, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
                } catch (failure: Exception) {
                    throw IOException("open $node read-only", failure)
                }
                devices += StructPollfd().apply {
                    this.fd = fd
                    events = OsConstants.POLLIN.toShort()
                }
            }
            onStarted(nodes)
            val polling = devices.toTypedArray()
            val buffer = ByteBuffer.allocate(if (Process.is64Bit()) 24 else 16).order(ByteOrder.nativeOrder())
            val errorEvents = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
            while (!isClosed()) {
                try {
                    Os.poll(polling, POLL_TIMEOUT_MS)
                } catch (failure: Exception) {
                    throw IOException("poll input devices", failure)
                }
                for ((index, device) in devices.withIndex()) {
                    if (device.revents.toInt() and errorEvents != 0) {
                        throw IOException("poll ${nodes[index]} returned ${device.revents}")
                    }
                    if (device.revents.toInt() and OsConstants.POLLIN == 0) continue
                    try {
                        val read = Os.read(device.fd, buffer.array(), 0, buffer.capacity())
                        if (read != buffer.capacity()) throw IOException("read $read bytes of an input_event")
                        decodeActionKeyInput(buffer, index)?.let(onKey)
                    } catch (failure: Exception) {
                        throw IOException("read ${nodes[index]}", failure)
                    }
                }
            }
        } finally {
            try {
                onStopped()
            } finally {
                for (device in devices) {
                    runCatching { Os.close(device.fd) }
                }
            }
        }
    }

    private fun discoverDevices(): List<String> {
        val devices = try {
            val machine = Os.uname().machine
            val wordBits = when {
                machine == "aarch64" || machine == "x86_64" -> 64
                machine.startsWith("arm") || machine.matches(Regex("i[3-6]86")) -> 32
                else -> throw IOException("unsupported kernel architecture $machine")
            }
            actionKeyInputNodes(File(PROC_DEVICES).readText(), wordBits)
        } catch (failure: Exception) {
            throw IOException("discover input devices in $PROC_DEVICES", failure)
        }
        if (devices.isEmpty()) throw IOException("no evdev node with KEY_F5 in $PROC_DEVICES")
        return devices
    }

    private companion object {
        const val PROC_DEVICES = "/proc/bus/input/devices"
        const val POLL_TIMEOUT_MS = 250
    }
}

private const val KEY_F5 = 63
private val eventHandler = Regex("event[0-9]+")
private val whitespace = Regex("\\s+")

internal fun actionKeyInputNodes(procDevices: String, wordBits: Int): List<String> =
    procDevices.split(Regex("\\r?\\n\\s*\\r?\\n")).flatMap { device ->
        val lines = device.lineSequence().toList()
        val bitmap = lines.firstOrNull { it.startsWith("B: KEY=") }
            ?.removePrefix("B: KEY=")?.trim()?.split(whitespace)
        val word = bitmap?.getOrNull(bitmap.lastIndex - KEY_F5 / wordBits)?.toULongOrNull(16)
        val mask = 1uL shl (KEY_F5 % wordBits)
        if (word == null || word and mask == 0uL) return@flatMap emptyList()
        lines.firstOrNull { it.startsWith("H: Handlers=") }
            ?.removePrefix("H: Handlers=")?.trim()?.split(whitespace).orEmpty()
            .filter(eventHandler::matches)
            .map { "/dev/input/$it" }
    }.distinct()

internal fun decodeActionKeyInput(buffer: ByteBuffer, deviceId: Int): ActionKeyEvent? {
    val fields = buffer.capacity() - 8
    val type = buffer.getShort(fields).toInt()
    val code = buffer.getShort(fields + 2).toInt()
    if (type == 0 && code == 3) throw IOException("evdev reported SYN_DROPPED")
    if (type != 1 || code != KEY_F5) return null
    val value = buffer.getInt(fields + 4)
    if (value !in 0..1) return null
    val seconds = if (fields == 16) buffer.getLong(0) else buffer.getInt(0).toLong()
    val micros = if (fields == 16) buffer.getLong(8) else buffer.getInt(4).toLong()
    if (seconds <= 0L || micros !in 0L..999_999L) throw IOException("invalid evdev timestamp")
    return ActionKeyEvent(seconds * 1_000L + micros / 1_000L, deviceId, value == 1)
}
