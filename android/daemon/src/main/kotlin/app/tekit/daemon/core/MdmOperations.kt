package app.tekit.daemon.core

import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException

/**
 * Writes the OEM MDM databases through the two setuid helpers. Each helper only reaches the
 * database of the package it runs as; the two-database writes are sequential and a failure of the
 * second one is reported as IO_ERROR because the first may already be committed.
 */
internal class MdmOperations(private val helpers: HelperClient) {
    /** Writes tekit's own row (ensure) or one subscribed App row (update-or-insert) into both DBs. */
    suspend fun upsert(app: MdmApp) {
        if (app.packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the app record has no package name")
        }
        val row = MdmAppRow.fromMdmApp(
            app,
            showHiding = if (app.packageName == Endpoints.APP_PACKAGE) 1 else 0,
        )
        if (app.packageName == Endpoints.APP_PACKAGE) {
            syncBoth(SyncPlan(ensureRow = row))
        } else {
            syncBoth(
                storePlan = SyncPlan.upsert(rows(MdmDatabase.STORE), row),
                servicePlan = SyncPlan.upsert(rows(MdmDatabase.SERVICE), row),
            )
        }
    }

    /** Deletes the package from both DBs; tekit's own record is never removed. */
    suspend fun remove(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(ErrorCode.BAD_REQUEST, "tekit's own MDM record cannot be removed")
        }
        syncBoth(SyncPlan(deletePackages = listOf(packageName)))
    }

    suspend fun rows(database: MdmDatabase): List<MdmAppRow> = helpers.listRows(database)

    /** `HIDE_APP_DB` lives only in the store database. */
    suspend fun hideSelf() {
        helpers.hidePackage(MdmDatabase.STORE, Endpoints.APP_PACKAGE)
    }

    /** Applies the same plan to both databases. */
    suspend fun syncBoth(plan: SyncPlan): Pair<SyncReply, SyncReply> = syncBoth(plan, plan)

    /**
     * Applies one plan per database. The second write's failure is IO_ERROR because the first
     * database may already be committed; the plans are incremental, so a retry is idempotent.
     */
    suspend fun syncBoth(storePlan: SyncPlan, servicePlan: SyncPlan): Pair<SyncReply, SyncReply> {
        val store = helpers.sync(MdmDatabase.STORE, storePlan)
        val service = try {
            helpers.sync(MdmDatabase.SERVICE, servicePlan)
        } catch (failure: RpcException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "the store database was written but the service database failed: ${failure.message}",
                failure,
            )
        }
        return store to service
    }

    suspend fun setAssistant(system: SystemContext) {
        system.putSecureString("assistant", Endpoints.ASSISTANT_COMPONENT)
    }
}
