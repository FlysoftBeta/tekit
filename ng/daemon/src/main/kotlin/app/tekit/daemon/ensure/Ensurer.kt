package app.tekit.daemon.ensure

import android.util.Log
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException

/** One piece of device state the ensure pass keeps at the value the App's policy needs. */
internal interface Ensurer {
    /** Stable short id for logs. */
    val id: String

    /** Reads the device and writes whatever is missing to reach the desired state; idempotent. */
    fun apply(policy: DevicePolicy)
}

/**
 * Runs one ensurer's write. A missing OEM package is expected and skipped; every other failure is
 * logged here, so one item never stops the rest of the pass.
 */
internal abstract class GuardedEnsurer : Ensurer {
    final override fun apply(policy: DevicePolicy) {
        try {
            ensure(policy)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) {
                Log.i(TAG, "$id is not available: ${failure.describe()}")
            } else {
                Log.w(TAG, "$id failed: ${failure.describe()}", failure)
            }
        } catch (failure: IllegalArgumentException) {
            Log.i(TAG, "$id is not available: ${failure.describe()}")
        } catch (failure: Throwable) {
            Log.w(TAG, "$id failed: ${failure.describe()}", failure)
        }
    }

    protected abstract fun ensure(policy: DevicePolicy)

    private companion object {
        const val TAG = "tekit-daemon-ensure"
    }
}
