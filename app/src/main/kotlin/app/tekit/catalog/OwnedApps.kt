package app.tekit.catalog

import app.tekit.ProductRuntime
import app.tekit.bridge.IDaemonService
import app.tekit.install.ManagedApps
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmDisguise
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.OwnedRowWriteParams
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.MdmDisguiseAssignment
import app.tekit.update.SelfApk
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The high-level owner side of the tekit-owned `APP_INFO` rows.
 *
 * `app.tekit` and every managed/scope package are owners with the same base-row and disguise
 * treatment. The disguise target is a package name and stays stable until it enters the owner set
 * or disappears from the catalogue; its `name`/`icon` are cached at selection time and are not
 * refreshed afterwards. Only affected owner rows are written, and a row leaving the role of a
 * disguise target is written before that target row changes or is deleted.
 */
internal object OwnedApps {
    private val lock = Mutex()
    private const val SELF = Endpoints.APP_PACKAGE

    @Volatile
    private var cachedSelf: CachedSelf? = null

    private data class CachedSelf(val sourceDir: String, val size: Long, val row: MdmRow)

    /**
     * App entry point: selects missing disguises, applies pending rows and re-registers self.
     *
     * [rewriteAll] is used during hydration, where the provider lost the tekit-owned rows; every
     * owner row is written again from its base (self from the App APK, managed packages from their
     * installed APK) instead of only the rows whose mapping changed.
     */
    suspend fun ensure(
        runtime: ProductRuntime,
        rewriteAll: Boolean = false,
        expectedDaemon: IDaemonService? = null,
    ): Unit = lock.withLock {
        val self = selfBaseRow(runtime)
        syncLocked(
            runtime,
            self,
            emptyMap(),
            refresh = rewriteAll,
            rewriteAll = rewriteAll,
            expectedDaemon = expectedDaemon,
        )
        writeSelfLocked(runtime, self, whitelist = true, refresh = true, expectedDaemon = expectedDaemon)
    }

    /** Repeats only the mapping repair; used after a catalogue sync removed target rows. */
    suspend fun sync(runtime: ProductRuntime, refresh: Boolean = false): Unit = lock.withLock {
        syncLocked(runtime, selfBaseRow(runtime), emptyMap(), refresh)
    }

    /** Makes [baseRow]'s package an owner and returns its disguised row. */
    suspend fun own(runtime: ProductRuntime, baseRow: MdmRow): MdmRow = lock.withLock {
        val self = selfBaseRow(runtime)
        val packageName = baseRow.packageName
        val plan = syncLocked(runtime, self, mapOf(packageName to baseRow))
        val assignment = plan[packageName]
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "no disguise for $packageName")
        val row = MdmDisguise.apply(baseRow, assignment.name, assignment.iconUrl)
        // The package may already have a valid assignment; installing still needs this new row.
        writeOwned(runtime, listOf(row), whitelist = false, refresh = false)
        return@withLock row
    }

    /** Drops [packageName] as an owner before its row is deleted. */
    suspend fun release(runtime: ProductRuntime, packageName: String): Unit = lock.withLock {
        val state = runtime.state
        val remaining = ownerPackages(state) - packageName
        val catalogue = catalogue(runtime)
        val bases = baseRows(runtime, remaining, selfBaseRow(runtime), catalogue)
        val mapping = computePlan(
            current = state.mdmDisguises,
            currentPending = state.mdmDisguisePending,
            owners = remaining,
            exclusions = remaining + packageName,
            catalogue = catalogue,
            bases = bases,
        )
        persistMappings(runtime, mapping)
        applyPending(runtime, state.mdmDisguises, mapping, bases)
    }

    /** Writes one owned row whose assignment already exists. */
    suspend fun writeOwnerRow(runtime: ProductRuntime, baseRow: MdmRow): MdmRow = lock.withLock {
        writeOwnerRowLocked(runtime, baseRow)
    }

    /** Writes the target self row before `update.install` starts. */
    suspend fun writeSelfTarget(runtime: ProductRuntime, apk: SelfApk) {
        val base = selfBaseRow(apk.versionCode, apk.versionName, apk.signature, apk.md5, apk.size)
        lock.withLock { writeOwnerRowLocked(runtime, base) }
    }

    /** Rewrites self from the version PackageManager now reports, after a failed self update. */
    suspend fun restoreSelf(runtime: ProductRuntime) {
        lock.withLock {
            val base = selfBaseRow(runtime)
            writeSelfLocked(runtime, base, whitelist = false, refresh = false)
        }
    }

    private suspend fun syncLocked(
        runtime: ProductRuntime,
        self: MdmRow,
        baseOverrides: Map<String, MdmRow>,
        refresh: Boolean = false,
        rewriteAll: Boolean = false,
        expectedDaemon: IDaemonService? = null,
    ): Map<String, MdmDisguiseAssignment> {
        val state = runtime.state
        val owners = ownerPackages(state)
        val catalogue = catalogue(runtime, expectedDaemon)
        val bases = baseRows(runtime, owners, self, catalogue) + baseOverrides
        val mapping = computePlan(
            current = state.mdmDisguises,
            currentPending = state.mdmDisguisePending,
            owners = owners,
            exclusions = owners,
            catalogue = catalogue,
            bases = bases,
        )
        persistMappings(runtime, mapping)
        applyPending(runtime, state.mdmDisguises, mapping, bases, refresh, rewriteAll, expectedDaemon)
        return mapping.assignments
    }

    private fun computePlan(
        current: Map<String, MdmDisguiseAssignment>,
        currentPending: Collection<String>,
        owners: Set<String>,
        exclusions: Set<String>,
        catalogue: List<MdmRow>,
        bases: Map<String, MdmRow>,
    ): MappingPlan {
        val assignments = current.filterKeys { it in owners }.toMutableMap()
        val pending: LinkedHashSet<String> =
            currentPending.filterTo(LinkedHashSet()) { it in owners }
        val targets = catalogue.mapTo(HashSet()) { it.packageName }
        for (owner in owners) {
            val base = bases[owner] ?: continue
            val existing = assignments[owner]
            val needsSelection =
                existing == null ||
                    existing.targetPackage.isBlank() ||
                    existing.targetPackage in exclusions ||
                    existing.targetPackage !in targets
            if (!needsSelection) {
                continue
            }
            val target = MdmDisguise.select(owner, catalogue, exclusions)
            val next =
                if (target != null) {
                    MdmDisguiseAssignment(target.packageName, target.name, target.iconUrl)
                } else {
                    MdmDisguiseAssignment("", base.name, base.iconUrl)
                }
            if (next != existing) {
                assignments[owner] = next
                pending += owner
            }
        }
        return MappingPlan(assignments, pending)
    }

    private fun persistMappings(runtime: ProductRuntime, plan: MappingPlan) {
        val state = runtime.state
        if (state.mdmDisguises == plan.assignments && state.mdmDisguisePending == plan.pending.toList()) {
            return
        }
        runtime.persistState { current ->
            current.copy(
                mdmDisguises = plan.assignments,
                mdmDisguisePending = plan.pending.toList(),
            )
        }
    }

    private suspend fun applyPending(
        runtime: ProductRuntime,
        before: Map<String, MdmDisguiseAssignment>,
        plan: MappingPlan,
        bases: Map<String, MdmRow>,
        refresh: Boolean = false,
        rewriteAll: Boolean = false,
        expectedDaemon: IDaemonService? = null,
    ) {
        val writable =
            if (rewriteAll) {
                plan.assignments.keys.filter { bases.containsKey(it) }
            } else {
                plan.pending.filter { plan.assignments.containsKey(it) && bases.containsKey(it) }
            }
        if (writable.isEmpty()) {
            return
        }
        val ordered = migrationOrder(before, writable)
        val rows = ordered.map { owner ->
            val assignment = plan.assignments.getValue(owner)
            MdmDisguise.apply(bases.getValue(owner), assignment.name, assignment.iconUrl)
        }
        writeOwned(runtime, rows, whitelist = false, refresh = refresh, expectedDaemon = expectedDaemon)
        runtime.persistState { state ->
            state.copy(
                mdmDisguisePending = state.mdmDisguisePending.filterNot { it in ordered },
            )
        }
    }

    /** Dependents are written before the package they used as their old disguise target. */
    private fun migrationOrder(
        before: Map<String, MdmDisguiseAssignment>,
        owners: List<String>,
    ): List<String> {
        val nodes = owners.toSet()
        val indegree = owners.associateWithTo(mutableMapOf()) { 0 }
        val edges = mutableMapOf<String, MutableList<String>>()
        for (owner in owners) {
            val target = before[owner]?.targetPackage ?: continue
            if (target in nodes && target != owner) {
                edges.getOrPut(owner) { mutableListOf() }.add(target)
                indegree[target] = indegree.getValue(target) + 1
            }
        }
        val queue = ArrayDeque(owners.filter { indegree.getValue(it) == 0 })
        val order = ArrayList<String>(owners.size)
        while (queue.isNotEmpty()) {
            val owner = queue.removeFirst()
            order += owner
            for (target in edges[owner].orEmpty()) {
                val remaining = indegree.getValue(target) - 1
                indegree[target] = remaining
                if (remaining == 0) {
                    queue.add(target)
                }
            }
        }
        if (order.size < owners.size) {
            order += owners.filterNot { it in order }
        }
        return order
    }

    private suspend fun writeSelfLocked(
        runtime: ProductRuntime,
        base: MdmRow,
        whitelist: Boolean,
        refresh: Boolean,
        expectedDaemon: IDaemonService? = null,
    ) {
        val assignment = runtime.state.mdmDisguises[SELF]
            ?: MdmDisguiseAssignment("", base.name, base.iconUrl)
        val row = MdmDisguise.apply(base, assignment.name, assignment.iconUrl)
        writeOwned(runtime, listOf(row), whitelist, refresh, expectedDaemon)
    }

    private suspend fun writeOwnerRowLocked(runtime: ProductRuntime, baseRow: MdmRow): MdmRow {
        val assignment = runtime.state.mdmDisguises[baseRow.packageName]
            ?: throw RpcException(
                ErrorCode.BAD_REQUEST,
                "no disguise for ${baseRow.packageName}",
            )
        val row = MdmDisguise.apply(baseRow, assignment.name, assignment.iconUrl)
        writeOwned(runtime, listOf(row), whitelist = false, refresh = false)
        return row
    }

    private suspend fun writeOwned(
        runtime: ProductRuntime,
        rows: List<MdmRow>,
        whitelist: Boolean,
        refresh: Boolean,
        expectedDaemon: IDaemonService? = null,
    ) {
        if (rows.isEmpty()) {
            return
        }
        runtime.daemonClient.call(
            Methods.MdmOwnedWrite,
            OwnedRowWriteParams(rows = rows, whitelist = whitelist, refresh = refresh),
            expectedDaemon = expectedDaemon,
        )
    }

    private suspend fun catalogue(runtime: ProductRuntime, expectedDaemon: IDaemonService? = null): List<MdmRow> =
        runtime.daemonClient.call(Methods.MdmApps, Unit, expectedDaemon = expectedDaemon).apps.map { it.row }

    private fun ownerPackages(state: AppState): Set<String> =
        (state.managedApps + state.mdmScope + state.installClaims.map { it.packageName } + SELF)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()

    private fun baseRows(
        runtime: ProductRuntime,
        owners: Set<String>,
        self: MdmRow,
        catalogue: List<MdmRow>,
    ): Map<String, MdmRow> = buildMap {
        put(SELF, self)
        val rows = catalogue.associateBy { it.packageName }
        for (owner in owners) {
            if (owner == SELF) continue
            // A live provider row is the base when one exists. A row that dehydrate removed is
            // rebuilt from the installed APK; a listed package that is not installed has no base.
            val base = rows[owner] ?: ManagedApps.installedMdmRow(runtime.appContext, owner)
            base?.let { put(owner, it) }
        }
    }

    private fun selfBaseRow(runtime: ProductRuntime): MdmRow {
        val context = runtime.appContext
        val sourceDir = context.applicationInfo?.sourceDir
            ?: throw IllegalStateException("the App has no source directory")
        val file = File(sourceDir)
        val size = file.length()
        val cached = cachedSelf
        if (cached != null && cached.sourceDir == sourceDir && cached.size == size) {
            return cached.row
        }
        val local = ManagedApps.inspect(context, file)
        val row = selfBaseRow(local.versionCode, local.versionName, local.signature, local.md5, local.size)
        cachedSelf = CachedSelf(sourceDir, size, row)
        return row
    }

    internal fun selfBaseRow(
        versionCode: Int,
        versionName: String,
        signature: String,
        md5: String,
        size: Long,
    ): MdmRow = MdmRow(
        appId = Endpoints.SELF_APP_ID,
        name = "tekit",
        iconUrl = null,
        packageName = SELF,
        downloadUrl = Endpoints.SELF_DOWNLOAD_PREFIX + md5 + ".apk",
        type = MdmDisguise.TYPE_TEKIT,
        size = size,
        versionCode = versionCode,
        versionName = versionName,
        signature = signature,
        md5 = md5,
        rating = 5.0f,
    )

    private data class MappingPlan(
        val assignments: Map<String, MdmDisguiseAssignment>,
        val pending: Set<String>,
    )
}
