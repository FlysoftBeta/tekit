package app.tekit.client

import app.tekit.protocol.DevicePolicy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reads the latest published policy at the point where each serialized send can start. */
internal class DevicePolicyUpdates(private val currentPolicy: () -> DevicePolicy) {
    private val lock = Mutex()

    suspend fun <T> withLatestPolicy(send: suspend (DevicePolicy) -> T): T =
        lock.withLock { send(currentPolicy()) }
}
