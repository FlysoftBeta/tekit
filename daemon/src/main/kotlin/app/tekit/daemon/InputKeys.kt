package app.tekit.daemon

import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.InputKeyFrames
import app.tekit.protocol.InputKeyEvent
import app.tekit.protocol.RpcError
import app.tekit.protocol.describe
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Measures AI-key holds by reading the input device directly.
 *
 * The key's event node belongs to `system`, which is exactly what tekit-daemon runs as, so this is
 * the only process that can open it: an accessibility service never receives the key on this ROM.
 * Reading evdev does not consume the event, so the vendor's own handler of the key still runs.
 *
 * One node is chosen from [DEVICES_FILE] in this order: a device whose key bitmap declares
 * [KEY_F5], a device named `gpio-keys`, then any device carrying a `kbd` handler. The bitmap is the
 * precise answer, but a vendor keyboard device does not always publish every key it can emit, and
 * the AI key is wired to `gpio-keys` on this hardware.
 */
internal class InputKeys {
    private val callbacks = CopyOnWriteArrayList<IDaemonCallback>()

    @Volatile
    private var running = false

    private var thread: Thread? = null

    /** The open node; [stop] closes it to end a read that is blocked waiting for the next event. */
    private var stream: FileInputStream? = null

    /**
     * Reports every completed hold to [callback] until it dies or [stop]. The device is opened on
     * the first subscriber, so a daemon with no App attached holds no descriptor. A device that
     * cannot be read answers its first subscriber with a failure frame instead of staying silent: a
     * silent subscription is indistinguishable from a user who never pressed the key.
     */
    fun subscribe(callback: IDaemonCallback) {
        val dead = IBinder.DeathRecipient {
            callbacks.remove(callback)
            if (callbacks.isEmpty()) stop()
        }
        try {
            callback.asBinder().linkToDeath(dead, 0)
        } catch (failure: RemoteException) {
            Log.w(TAG, "the App died before the key subscription: ${failure.describe()}")
            return
        }
        callbacks.add(callback)
        val refusal = start()
        if (refusal != null) {
            reject(callback, refusal)
            return
        }
        // Confirm the subscription immediately. `startKeyEvents` is oneway, so a daemon that does
        // not know the transaction drops it silently; an acknowledgement is the only way the App can
        // tell "no key pressed yet" from "the daemon never subscribed".
        deliverArmed(callback)
    }

    fun stop() {
        callbacks.clear()
        val open = synchronized(this) {
            running = false
            val current = stream
            stream = null
            thread?.interrupt()
            thread = null
            current
        }
        // Closing is what ends a read already blocked on the node; the interrupt alone would leave
        // it parked until the next keystroke.
        open?.let(::closeQuietly)
    }

    /** Starts the reader; answers the reason the device stays unreadable, or null when reading. */
    private fun start(): String? {
        synchronized(this) {
            if (running) return null
            val node = chooseDevice()
            if (node == null) {
                val message = "no readable input device for key $KEY_F5"
                Log.w(TAG, message)
                return message
            }
            running = true
            Log.i(TAG, "reading the AI key from ${node.path}")
            thread = Thread({ read(node) }, THREAD_NAME).apply {
                isDaemon = true
                start()
            }
            return null
        }
    }

    /**
     * The node that reports the AI key, or null when nothing usable is listed.
     *
     * A declared [KEY_F5] wins; otherwise the vendor keyboard device is used, because a gpio-keys
     * bitmap does not necessarily list the scan codes its keylayout maps. Every candidate is opened
     * before it is accepted, so an unreadable node never becomes the answer.
     */
    private fun chooseDevice(): File? {
        val text = try {
            File(DEVICES_FILE).readText()
        } catch (failure: IOException) {
            Log.w(TAG, "could not read $DEVICES_FILE: ${failure.describe()}")
            return null
        }
        val candidates = parseDevices(text)
        val byKeys = candidates.firstOrNull { it.declaresF5 }
        val byName = candidates.firstOrNull { it.name.contains(GPIO_KEYS_NAME) }
        val byHandler = candidates.firstOrNull { it.hasKeyboardHandler }
        for (candidate in listOf(byKeys, byName, byHandler)) {
            val node = candidate?.node ?: continue
            if (opens(node)) {
                Log.i(TAG, "using input device ${candidate.name.ifEmpty { "(unnamed)" }}")
                return node
            }
        }
        return null
    }

    /** One `/proc/bus/input/devices` block. */
    private class Device(
        val node: File,
        val name: String,
        val declaresF5: Boolean,
        val hasKeyboardHandler: Boolean,
    )

    private fun parseDevices(text: String): List<Device> {
        val devices = mutableListOf<Device>()
        for (block in text.split("\n\n")) {
            val event = block.lineSequence()
                .firstOrNull { it.startsWith(HANDLERS_PREFIX) }
                ?.removePrefix(HANDLERS_PREFIX)
                ?.trim()
                ?.split(' ')
                ?.firstOrNull { it.startsWith("event") }
                ?: continue
            val name = block.lineSequence()
                .firstOrNull { it.startsWith(NAME_PREFIX) }
                ?.removePrefix(NAME_PREFIX)
                ?.trim()
                ?.removeSurrounding("\"")
                .orEmpty()
            val keys = block.lineSequence()
                .firstOrNull { it.startsWith(KEY_PREFIX) }
                ?.removePrefix(KEY_PREFIX)
                .orEmpty()
            devices += Device(
                node = File(DEVICE_DIR, event),
                name = name,
                declaresF5 = keyBitmapListsF5(keys),
                hasKeyboardHandler = block.lineSequence()
                    .firstOrNull { it.startsWith(HANDLERS_PREFIX) }
                    ?.contains("kbd") == true,
            )
        }
        return devices
    }

    /** Whether a subscription's device can be opened at all. */
    private fun opens(node: File): Boolean = try {
        FileInputStream(node).close()
        true
    } catch (failure: IOException) {
        Log.w(TAG, "cannot open ${node.path}: ${failure.describe()}")
        false
    }

    /** Fails a subscription the reader could not serve, once. */
    private fun reject(callback: IDaemonCallback, reason: String) {
        callbacks.remove(callback)
        try {
            callback.onFrame(
                FrameCodec.encode(
                    Frame.Failure(0, RpcError(ErrorCode.UNAVAILABLE, "the AI key is unreadable: $reason")),
                ),
            )
        } catch (failure: RemoteException) {
            Log.w(TAG, "could not report the missing input device: ${failure.describe()}")
        }
    }

    /**
     * Reads fixed-size records until [stop].
     *
     * A read on an evdev node blocks until the next event, and interrupting the thread does not
     * return it, so [stop] closes the descriptor instead and the blocked read fails with an IO
     * error. Without that a restarted subscription would leave the old reader on the same node and
     * every press would be reported twice.
     */
    private fun read(node: File) {
        val input = try {
            FileInputStream(node)
        } catch (failure: IOException) {
            Log.w(TAG, "cannot open ${node.path}: ${failure.describe()}")
            running = false
            return
        }
        // [stop] may have run between the open and this point; publishing the stream under the same
        // lock is what makes that case visible instead of leaving a reader nobody can stop.
        val stoppedEarly = synchronized(this) {
            if (running) {
                stream = input
                false
            } else {
                true
            }
        }
        if (stoppedEarly) {
            closeQuietly(input)
            return
        }
        var pressedAt = 0L
        try {
            val record = ByteArray(RECORD_SIZE)
            while (running) {
                var filled = 0
                while (filled < record.size) {
                    val count = input.read(record, filled, record.size - filled)
                    if (count < 0) return
                    filled += count
                }
                if (readShort(record, TYPE_OFFSET) != EV_KEY) continue
                if (readShort(record, CODE_OFFSET) != KEY_F5) continue
                when (readInt(record, VALUE_OFFSET)) {
                    // 1 is a press, 0 a release; 2 is an autorepeat, which neither starts nor
                    // ends a hold.
                    1 -> if (pressedAt == 0L) pressedAt = SystemClock.elapsedRealtime()
                    0 -> {
                        val started = pressedAt
                        pressedAt = 0L
                        if (started != 0L) {
                            deliver(SystemClock.elapsedRealtime() - started)
                        }
                    }
                }
            }
        } catch (failure: IOException) {
            // Reached on every stop: the descriptor was closed under the blocked read.
            Log.i(TAG, "stopped reading ${node.path}: ${failure.describe()}")
        } catch (failure: RuntimeException) {
            Log.w(TAG, "stopped reading ${node.path}: ${failure.describe()}", failure)
        } finally {
            synchronized(this) {
                stream = null
                running = false
            }
            closeQuietly(input)
        }
    }

    /** Sends one hold to every subscriber; a dead one is dropped on the failure. */
    private fun deliver(heldMs: Long) {
        if (heldMs <= 0L) return
        Log.i(TAG, "the AI key was held ${heldMs}ms")
        send(callbacks.map { it }, InputKeyFrames.hold(heldMs))
    }

    /** Acknowledges that the input device is open, so the App knows the subscription is live. */
    private fun deliverArmed(callback: IDaemonCallback) {
        Log.i(TAG, "the AI key subscription is armed")
        send(listOf(callback), InputKeyFrames.armed())
    }

    private fun send(targets: List<IDaemonCallback>, frame: String) {
        for (callback in targets) {
            try {
                callback.onFrame(frame)
            } catch (failure: RemoteException) {
                callbacks.remove(callback)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not deliver a key event: ${failure.describe()}")
                callbacks.remove(callback)
            }
        }
    }

    /** Closes [input], keeping a failure out of the stop path. */
    private fun closeQuietly(input: FileInputStream) {
        try {
            input.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close the input device: ${failure.describe()}")
        }
    }

    private fun readShort(bytes: ByteArray, offset: Int): Int =        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    internal companion object {
        const val TAG = "tekit-daemon-input"

        /** `/proc/bus/input/devices` on every kernel these systems ship. */
        const val DEVICES_FILE = "/proc/bus/input/devices"

        const val DEVICE_DIR = "/dev/input"
        const val NAME_PREFIX = "N: Name="
        const val KEY_PREFIX = "B: KEY="
        const val HANDLERS_PREFIX = "H: Handlers="

        /** The name the vendor's keylayout file is derived from. */
        const val GPIO_KEYS_NAME = "gpio-keys"

        /** `KEY_F5`, the key the vendor keylayout maps the AI key to. */
        const val KEY_F5 = 63

        /** `EV_KEY` in the evdev type space. */
        const val EV_KEY = 1

        /**
         * `struct input_event` on 64-bit: `timeval` is two 8-byte longs, then type, code and value.
         * A 32-bit userspace would pack it differently, and every platform this ships on is 64-bit.
         */
        const val RECORD_SIZE = 24
        const val TYPE_OFFSET = 16
        const val CODE_OFFSET = 18
        const val VALUE_OFFSET = 20

        const val THREAD_NAME = "tekit-ai-key"
    }
}

/**
 * Whether a `Key=` bitmap from `/proc/bus/input/devices` lists `KEY_F5`.
 *
 * The kernel prints the key set as space-separated words, highest word first, so the words joined
 * form one big-endian bit string: bit *n* sits the *n*-th bit from the right, whatever word width
 * the kernel used. `KEY_F5` is 63, the top bit of the rightmost 64-bit word.
 */
internal fun keyBitmapListsF5(bitmap: String): Boolean {
    val hex = bitmap.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    val index = hex.length - HEX_PER_64_BITS
    if (index < 0) return false
    val digit = hex[index].digitToIntOrNull(16) ?: return false
    return digit and 0b1000 != 0
}

/** A 64-bit word is 16 hex digits. */
private const val HEX_PER_64_BITS = 16
