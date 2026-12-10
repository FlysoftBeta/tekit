package app.tekit.daemon.core.deploy

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe

internal class UploadProgress(var received: Long, val total: Long)

/** The upload of one package into `staging/current`; it exists only while the phase is PREPARING. */
internal class UploadSession(val versionCode: Int, val versionName: String) {
    val files = mutableMapOf<String, UploadProgress>()
}

/**
 * What [Updater] knows about the update. The record on disk owns the phase; [Loaded] only caches
 * it, so nothing is answered before the record has been read.
 */
internal sealed interface UpdaterState {
    /** `state/update.json` is read once the user has unlocked the device. */
    data object Loading : UpdaterState

    /** The record exists but could not be read; every call reports why. */
    class Unreadable(val failure: RpcException) : UpdaterState

    /** [upload] is the open upload session; it exists exactly while [status] is PREPARING with an upload. */
    class Loaded(val status: UpdateStatus, val upload: UploadSession? = null) : UpdaterState {
        init {
            require(upload == null || status.phase == UpdatePhase.PREPARING) {
                "an upload session needs the preparing phase, not ${status.phase}"
            }
        }
    }

    /** The loaded state, or the transient/read failure that says why there is none yet. */
    fun loaded(): Loaded = when (this) {
        is Loaded -> this
        Loading -> throw RpcException(
            ErrorCode.UNAVAILABLE,
            "the update state is loading; waiting for the user to unlock the device",
        )
        is Unreadable -> throw RpcException(
            failure.code,
            "could not read the update state: ${failure.describe()}",
            failure,
        )
    }

    fun statusOrNull(): UpdateStatus? = (this as? Loaded)?.status
}
