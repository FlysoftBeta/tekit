package app.tekit.runtime

import android.content.Context
import app.tekit.protocol.describe
import app.tekit.mihomo.MihomoCore
import app.tekit.vpn.MihomoConfigStore
import app.tekit.vpn.ProfileStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Serializes file mutations and profile validation on the App scope. */
internal class ConfigOperations(context: Context, private val scope: CoroutineScope) {
    private val store = MihomoConfigStore(ProfileStore(context).homeDir)
    private val lock = Mutex()

    suspend fun <T> read(block: (MihomoConfigStore) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block(store) }
    }

    fun ensureProfile() = submit { store.ensureProfile() }

    fun save(path: String, content: String) = submit {
        store.writeText(path, content)
        if (path == MihomoConfigStore.PROFILE) validate(content) else null
    }

    fun createFile(path: String) = submit { store.createFile(path) }

    fun createDirectory(path: String) = submit { store.createDirectory(path) }

    fun rename(path: String, name: String) = submit { store.rename(path, name) }

    fun delete(path: String) = submit { store.delete(path) }

    private fun <T> submit(action: () -> T) = scope.async {
        lock.withLock { withContext(Dispatchers.IO) { action() } }
    }

    private fun validate(content: String): String? = try {
        MihomoCore.validate(store.root.absolutePath, content)
    } catch (failure: RuntimeException) {
        failure.describe()
    } catch (failure: LinkageError) {
        failure.describe()
    }
}
