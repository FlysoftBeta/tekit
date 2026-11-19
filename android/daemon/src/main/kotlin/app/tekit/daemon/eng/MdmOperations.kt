package app.tekit.daemon.eng

import app.tekit.daemon.common.MdmTargets
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmDeleteCount
import app.tekit.protocol.MdmDeleteResult
import app.tekit.protocol.MdmPackages
import app.tekit.protocol.MdmRowResult
import app.tekit.protocol.MdmWriteResult
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException

/**
 * MDM database operations for the App. A cmdsrvpriv can only reach the database of its own
 * package, so each operation runs once per MDM application and the results are merged here.
 */
internal class MdmOperations(private val priv: PrivForwarder) {
    suspend fun upsert(app: MdmApp): MdmWriteResult {
        val (store, service) = onBothTargets("mdmUpsert") { target ->
            priv.forward(target, Methods.PrivMdmUpsert, app).rowId
        }
        return MdmWriteResult(store, service)
    }

    suspend fun remove(packageName: String): MdmDeleteResult {
        val params = PackageParams(packageName)
        val (store, service) = onBothTargets("mdmRemove") { target ->
            priv.forward(target, Methods.PrivMdmRemove, params).deleted
        }
        return MdmDeleteResult(store, service)
    }

    /** Only packages present in both databases count as fully managed. */
    suspend fun packages(): MdmPackages {
        val (store, service) = onBothTargets("mdmPackages") { target ->
            priv.forward(target, Methods.PrivMdmPackages, Unit).packages
        }
        val serviceSet = service.toSet()
        return MdmPackages(store.filter { it in serviceSet })
    }

    private suspend fun <R> onBothTargets(operation: String, call: suspend (String) -> R): Pair<R, R> {
        val results = mutableListOf<R>()
        for (target in MdmTargets.all) {
            try {
                results += call(target)
            } catch (failure: RpcException) {
                if (results.isEmpty()) throw failure
                val completed = MdmTargets.all.take(results.size).joinToString { it.removePrefix("com.iflytek.mdm") }
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "$operation wrote $completed but failed on " +
                        "${target.removePrefix("com.iflytek.mdm")}: ${failure.code}: ${failure.message}",
                    failure,
                )
            }
        }
        return results[0] to results[1]
    }
}
