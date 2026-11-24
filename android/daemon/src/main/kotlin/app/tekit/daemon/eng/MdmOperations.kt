package app.tekit.daemon.eng

import app.tekit.daemon.common.Framework
import app.tekit.daemon.common.MdmTargets
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmDeleteResult
import app.tekit.protocol.MdmPackages
import app.tekit.protocol.MdmRemoteApp
import app.tekit.protocol.MdmRemoteResult
import app.tekit.protocol.MdmWriteResult
import app.tekit.protocol.RpcException

/**
 * MDM database operations for the App. The native cmdsrv starts one setuid cmdsrvpriv per MDM
 * package, so each operation runs once per target and the results are merged here. eng resolves
 * the UIDs because the native command chain has no PackageManager.
 */
internal class MdmOperations(private val cmdSrv: CmdSrvLink) {
    suspend fun upsert(app: MdmApp): MdmWriteResult {
        val (store, service) = onBothTargets("mdmUpsert") { target, uid ->
            cmdSrv.upsertMdm(target, uid, app)
        }
        return MdmWriteResult(store, service)
    }

    suspend fun remove(packageName: String): MdmDeleteResult {
        val (store, service) = onBothTargets("mdmRemove") { target, uid ->
            cmdSrv.removeMdm(target, uid, packageName)
        }
        return MdmDeleteResult(store, service)
    }

    /** Only packages present in both databases count as fully managed. */
    suspend fun packages(): MdmPackages {
        val (store, service) = onBothTargets("mdmPackages") { target, uid ->
            cmdSrv.listMdmPackages(target, uid)
        }
        val serviceSet = service.toSet()
        return MdmPackages(store.filter { it in serviceSet })
    }

    /** Modification time and size of both databases, keyed by target package. */
    suspend fun mtime(): Map<String, MdmFileStat> {
        val (store, service) = onBothTargets("mdmMtime") { target, uid ->
            cmdSrv.mtimeMdm(target, uid)
        }
        return mapOf(MdmTargets.STORE to store, MdmTargets.SERVICE to service)
    }

    /** Enqueues one mdmservice remote download and starts its service. */
    suspend fun remote(app: MdmRemoteApp): MdmRemoteResult {
        val uid = Framework.packageUid(MdmTargets.SERVICE, USER_ID)
        val rowId = cmdSrv.remoteMdm(MdmTargets.SERVICE, uid, app)
        val started = try {
            cmdSrv.startRemoteDownload()
            true
        } catch (failure: RpcException) {
            false
        }
        return MdmRemoteResult(rowId, started)
    }

    /** Hides tekit in the OEM store; missing store DB is not fatal during bootstrap. */
    suspend fun hideSelf(): Boolean {
        val uid = Framework.packageUid(MdmTargets.STORE, USER_ID)
        return try {
            cmdSrv.hideMdmApp(MdmTargets.STORE, uid, SELF_PACKAGE)
            true
        } catch (failure: RpcException) {
            false
        }
    }

    /** Sets the system assistant component through the root command server. */
    suspend fun setAssistant(): Boolean {
        return try {
            cmdSrv.setAssistant(ASSISTANT_COMPONENT)
            true
        } catch (failure: RpcException) {
            false
        }
    }

    /** Best-effort visibility setup; each step is independent so a missing DB does not block. */
    suspend fun applyVisibility(): Unit {
        setAssistant()
        hideSelf()
    }

    private suspend fun <R> onBothTargets(
        operation: String,
        call: suspend (target: String, uid: Int) -> R,
    ): Pair<R, R> {
        val results = mutableListOf<R>()
        for (target in MdmTargets.all) {
            val uid = Framework.packageUid(target, USER_ID)
            try {
                results += call(target, uid)
            } catch (failure: RpcException) {
                if (results.isEmpty()) throw failure
                val completed = MdmTargets.all.take(results.size).joinToString { it.removePrefix("com.iflytek.mdm") }
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "$operation failed on ${target.removePrefix("com.iflytek.mdm")} after $completed: " +
                        "${failure.code}: ${failure.message}",
                    failure,
                )
            }
        }
        return results[0] to results[1]
    }

    private companion object {
        const val USER_ID = 0
        const val SELF_PACKAGE = "app.tekit"
        const val ASSISTANT_COMPONENT = "app.tekit/app.tekit.AssistantActivity"
    }
}
