package app.tekit.daemon.core

import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.MdmReconcileResult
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
        if (app.packageName == Endpoints.APP_PACKAGE) {
            writeSelf()
            return
        }
        val row = MdmAppRow.fromMdmApp(app)
        syncBoth(
            storePlan = SyncPlan.upsert(rows(MdmDatabase.STORE), row),
            servicePlan = SyncPlan.upsert(rows(MdmDatabase.SERVICE), row),
        )
    }

    /**
     * tekit's own row in both databases. The service database keeps the whitelist entry and the
     * store database lists it; losing the store row makes mdmservice silently uninstall tekit as an
     * unknown app. The display fields are borrowed from one randomly chosen existing entry.
     */
    suspend fun selfRow(): MdmAppRow = SelfRecord.row(Release.manifestOrThrow(), disguise())

    /** Asserts tekit's own row in both databases and marks it hidden in the store. */
    suspend fun writeSelf() {
        syncBoth(SyncPlan(ensureRow = selfRow()))
        helpers.hidePackage(MdmDatabase.STORE, Endpoints.APP_PACKAGE)
    }

    /**
     * Startup reconcile: deletes every row whose package is in [scope] but not in [managed] (tekit's
     * own row excepted), re-asserts tekit's own row and marks it hidden. Rows outside [scope] are the
     * OEM's and are never touched. Managed rows are kept but not rewritten — teksystemd has no
     * authoritative data for third-party apps and the whitelist only needs the row to exist — so a
     * managed package missing a row is reported in [MdmReconcileResult.missing] instead.
     */
    suspend fun reconcile(scope: Set<String>, managed: Set<String>): MdmReconcileResult {
        val self = selfRow()
        val storeRows = rows(MdmDatabase.STORE)
        val serviceRows = rows(MdmDatabase.SERVICE)
        val (store, service) = syncBoth(
            storePlan = SyncPlan.reconcile(storeRows, scope, managed, self),
            servicePlan = SyncPlan.reconcile(serviceRows, scope, managed, self),
        )
        helpers.hidePackage(MdmDatabase.STORE, Endpoints.APP_PACKAGE)
        val storePackages = storeRows.mapTo(HashSet()) { it.packageName }
        val servicePackages = serviceRows.mapTo(HashSet()) { it.packageName }
        val missing = managed.filter { it !in storePackages || it !in servicePackages }.sorted()
        return MdmReconcileResult(
            deleted = store.deleted + service.deleted,
            storeRows = store.total,
            serviceRows = service.total,
            missing = missing,
        )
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

    /**
     * The existing entry whose display fields tekit's row borrows. It is chosen once and written to
     * both databases, so the store and the service list tekit identically. The store database is
     * preferred because it is the catalogue the OEM store shows.
     */
    private suspend fun disguise(): MdmAppRow? {
        val store = rows(MdmDatabase.STORE)
        val candidates = if (store.isEmpty()) rows(MdmDatabase.SERVICE) else store
        return candidates
            .filter { it.packageName != Endpoints.APP_PACKAGE && it.name.isNotBlank() }
            .randomOrNull()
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
