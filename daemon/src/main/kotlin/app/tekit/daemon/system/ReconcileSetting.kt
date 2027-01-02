package app.tekit.daemon.system

import android.util.Log
import app.tekit.daemon.Lifecycle
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException

/** Checks write authority and keeps an unavailable setting from blocking other resources. */
internal inline fun reconcileSetting(permit: Lifecycle.Exclusive, name: String, write: () -> Unit) {
    permit.requireActive()
    try {
        write()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) {
            Log.i("tekit-daemon-policy", "$name is not available: ${failure.describe()}")
        } else {
            Log.w("tekit-daemon-policy", "$name failed: ${failure.describe()}", failure)
        }
    } catch (failure: Exception) {
        Log.w("tekit-daemon-policy", "$name failed: ${failure.describe()}", failure)
    } catch (failure: LinkageError) {
        Log.w("tekit-daemon-policy", "$name is not supported: ${failure.describe()}", failure)
    }
}
