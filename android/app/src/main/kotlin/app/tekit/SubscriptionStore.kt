package app.tekit

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import app.tekit.protocol.WireJson
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable

/** The App-owned subscription set; the MDM databases are only an execution medium. */
@Serializable
internal data class SubscriptionRecord(
    val version: Int = VERSION,
    val packages: List<String> = emptyList(),
) {
    companion object {
        const val VERSION = 1
    }
}

/**
 * The App's own subscription set in device-protected `files/subscriptions.json`. It is the only
 * place the App remembers which packages tekit manages, so the MDM databases never have to be read.
 */
internal class SubscriptionStore(context: Context) {
    private val file: File = context.createDeviceProtectedStorageContext().filesDir.resolve(FILE)

    fun read(): Set<String> {
        if (!file.isFile) return emptySet()
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw IllegalStateException("could not read $file", failure)
        }
        val record = try {
            WireJson.json.decodeFromString(SubscriptionRecord.serializer(), text)
        } catch (failure: SerializationException) {
            throw IllegalStateException("corrupt subscription record", failure)
        }
        if (record.version != SubscriptionRecord.VERSION) {
            throw IllegalStateException("unsupported subscription record version ${record.version}")
        }
        return record.packages.filter { it.isNotBlank() }.toSet()
    }

    fun write(packages: Set<String>) {
        val record = SubscriptionRecord(packages = packages.filter { it.isNotBlank() }.sorted())
        val text = WireJson.json.encodeToString(SubscriptionRecord.serializer(), record) + "\n"
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(text.toByteArray())
            atomic.finishWrite(stream)
        } catch (failure: IOException) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    private companion object {
        const val FILE = "subscriptions.json"
    }
}

/** Logs the corrupt state once instead of hiding it; the caller decides what the UI shows. */
internal fun IllegalStateException.logSubscriptions() {
    Log.e("Subscriptions", "Subscription store is unusable", this)
}
