package app.tekit.daemon

import android.os.ParcelFileDescriptor
import android.os.Process
import app.tekit.protocol.Frame
import app.tekit.protocol.Handlers
import kotlinx.coroutines.Job

/** Runs generic Binder calls with one synthetic Primary attachment and inert fixture handlers. */
class RegistryFixtureDispatcher(handlers: Handlers) {
    private val primary = object : DaemonCaller {
        override val appUid = Process.myUid()
    }
    private val lifecycle = Lifecycle().apply { startServing() }
    private val dispatcher = DaemonCallDispatcher(
        handlers = handlers,
        fileHandlers = FileHandlers(),
        session = { primary },
        companionSession = { null },
        firstSession = Job().apply { complete() },
        exclusive = { method -> lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS) },
    )

    suspend fun dispatch(
        callerUid: Int,
        method: String?,
        paramsJson: String?,
        files: List<ParcelFileDescriptor>,
        requiresFile: Boolean,
    ): Frame = dispatcher.dispatch(callerUid, method, paramsJson, files, requiresFile)
}
