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
    /**
     * Writes one subscribed App row (update-or-insert) into both DBs. tekit's own row only goes to
     * the service database here; its store row lives just for an install ([withSelfInStore]).
     */
    suspend fun upsert(app: MdmApp) {
        if (app.packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the app record has no package name")
        }
        val row = MdmAppRow.fromMdmApp(
            app,
            showHiding = if (app.packageName == Endpoints.APP_PACKAGE) 1 else 0,
        )
        if (app.packageName == Endpoints.APP_PACKAGE) {
            assertSelf(row)
            return
        }
        syncBoth(
            storePlan = SyncPlan.upsert(rows(MdmDatabase.STORE), row),
            servicePlan = SyncPlan.upsert(rows(MdmDatabase.SERVICE), row),
        )
    }

    /** tekit's own whitelist row; the service database keeps it, the store does not. */
    suspend fun assertSelf(row: MdmAppRow) {
        helpers.sync(MdmDatabase.SERVICE, SyncPlan(ensureRow = row))
    }

    /**
     * Runs [install] with tekit's own row present in the store database, which is where the OEM
     * store reads it while it installs the package. The row is deleted again whether the install
     * succeeds or fails, so tekit does not stay listed in the store.
     */
    suspend fun withSelfInStore(row: MdmAppRow, install: suspend () -> Unit) {
        helpers.sync(MdmDatabase.STORE, SyncPlan(ensureRow = row))
        helpers.hidePackage(MdmDatabase.STORE, Endpoints.APP_PACKAGE)
        try {
            install()
        } finally {
            helpers.sync(MdmDatabase.STORE, SyncPlan(deletePackages = listOf(Endpoints.APP_PACKAGE)))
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
