package app.tekit.dock

import app.tekit.protocol.RecentTask
import app.tekit.ui.LauncherApp
import kotlin.math.round

/**
 * The app grid entry that opens the system Bluetooth settings. It is offered while Bluetooth is
 * allowed; it can be pinned like a package, but it has no use record and no card of its own.
 */
internal const val BLUETOOTH_SHORTCUT = "app.tekit.shortcut.bluetooth"

/** One card of the dock: [title] over a thumbnail, keyed for the list by [key]. */
internal data class DockCard(
    val key: String,
    val packageName: String,
    /** Flattened component whose icon the card shows; null means the application icon. */
    val component: String?,
    val title: String,
    /** The application label, shown under [title] when the two differ. */
    val subtitle: String?,
    /** When the card's tasks were last active, or for a [DockCardState.Recent] card the last use. */
    val lastActiveAt: Long,
    /** The package's frecency; sizes the tile. */
    val score: Double,
    val state: DockCardState,
)

/** The task to go back to, and every other card by last use. The covered task is not a card. */
internal data class DockBoard(val previous: DockCard?, val others: List<DockCard>) {
    val cards: List<DockCard> get() = listOfNotNull(previous) + others
}

internal sealed interface DockCardState {
    /** The ready Daemon attachment that supplied the board. */
    val generation: Long

    /**
     * Recent tasks: tapping brings the first of [taskIds] to the front, closing removes all of
     * them. The default presentation has one task per card; app adaptations may fold several.
     */
    data class Task(
        override val generation: Long,
        val taskIds: List<Int>,
        /** The task has a live process; false for tasks restored from disk. */
        val running: Boolean,
    ) : DockCardState

    /** An app launched from the app grid that has no task now; tapping launches it again. */
    data class Recent(override val generation: Long) : DockCardState
}

/** Everything one presentation of the dock is built from. */
internal data class DockInput(
    val tasks: List<RecentTask>,
    val generation: Long,
    val history: DockHistory,
    val now: Long,
    /** Flattened components whose tasks are never shown: the dock itself. */
    val hiddenActivities: Set<String>,
    /** Packages that never get a card, from a task or from the use history. */
    val hiddenPackages: Set<String> = emptySet(),
    val appLabel: (String) -> String,
    val installed: (String) -> Boolean,
)

/**
 * Turns recent tasks and the use history into dock cards. The task the dock covers is left out;
 * the most recent of the others keeps a fixed place, so going back is always one tap in the same
 * spot, and the rest follow their last use.
 *
 * Task presentation is split per package so an app adaptation (hiding an app's trivial
 * activities, merging its documents into one card) only has to replace [presentPackage].
 */
internal object DockPresenter {
    const val MAX_RECENT_CARDS = 12

    fun present(input: DockInput): DockBoard {
        val scores = input.history.packages.associate {
            it.packageName to quantize(Frecency.score(it, input.now))
        }
        val visible = input.tasks.filter {
            it.baseActivity !in input.hiddenActivities && it.packageName !in input.hiddenPackages
        }
        val byRecency = visible
            .groupBy { it.packageName }
            .flatMap { (packageName, group) ->
                presentPackage(group, input.generation, input.appLabel(packageName), scores[packageName] ?: 0.0)
            }
            .sortedByDescending { it.lastActiveAt }
        val first = byRecency.firstOrNull()
        // The foreground package is whoever resumed last, which may be another app's activity
        // running inside the task (a sign-in page, a picker); the task's top activity names it.
        val firstTask = first?.let { card ->
            visible.first { it.taskId == (card.state as DockCardState.Task).taskIds.first() }
        }
        val firstTop = firstTask?.let { it.topActivity?.substringBefore('/') ?: it.packageName }
        val covered = first != null && input.history.foreground.let { it == first.packageName || it == firstTop }
        val shown = if (covered) byRecency.drop(1) else byRecency
        val taskPackages = byRecency.map { it.packageName }.toSet()
        val recent = input.history.packages
            .filter {
                input.history.offers(it) &&
                    it.packageName !in taskPackages &&
                    it.packageName !in input.hiddenPackages &&
                    input.installed(it.packageName)
            }
            .sortedByDescending { scores.getValue(it.packageName) }
            .take(MAX_RECENT_CARDS)
            .map { use ->
                DockCard(
                    key = "app-${use.packageName}",
                    packageName = use.packageName,
                    component = null,
                    title = input.appLabel(use.packageName),
                    subtitle = null,
                    lastActiveAt = use.lastUsedAt,
                    score = scores.getValue(use.packageName),
                    state = DockCardState.Recent(input.generation),
                )
            }
        val others = (shown.drop(1) + recent).sortedByDescending { it.lastActiveAt }
        return DockBoard(shown.firstOrNull(), others)
    }

    /** The score written into a card; four decimals keep a quiet refresh from rebuilding the board. */
    private fun quantize(score: Double): Double = round(score * 10_000.0) / 10_000.0

    /** Default presentation: every task is its own card. */
    private fun presentPackage(
        tasks: List<RecentTask>,
        generation: Long,
        appLabel: String,
        score: Double,
    ): List<DockCard> = tasks.map { task ->
        val title = task.label ?: appLabel
        DockCard(
            key = "task-${task.taskId}",
            packageName = task.packageName,
            component = task.baseActivity,
            title = title,
            subtitle = appLabel.takeIf { it != title },
            lastActiveAt = task.lastActiveAt,
            score = score,
            state = DockCardState.Task(generation, listOf(task.taskId), running = task.running),
        )
    }
}

/** The app grid's two sections; an app is in exactly one. */
internal data class AppGrid(val pinned: List<LauncherApp>, val others: List<LauncherApp>) {
    companion object {
        /** Pinned apps keep their pin order; the rest follow frecency, unused ones by label. */
        fun arrange(apps: List<LauncherApp>, history: DockHistory, now: Long): AppGrid {
            val byPackage = apps.associateBy { it.packageName }
            val scores = history.packages.associate { it.packageName to Frecency.score(it, now) }
            return AppGrid(
                pinned = history.pinned.mapNotNull(byPackage::get),
                others = apps
                    .filter { it.packageName !in history.pinned }
                    .sortedWith(
                        compareByDescending<LauncherApp> { scores[it.packageName] ?: 0.0 }
                            .thenBy { it.label.lowercase() },
                    ),
            )
        }
    }
}

/** How long ago a task was used, as the dock words it. */
internal sealed interface Elapsed {
    data object JustNow : Elapsed
    data class Minutes(val count: Int) : Elapsed
    data class Hours(val count: Int) : Elapsed
    data object Yesterday : Elapsed
    data class Days(val count: Int) : Elapsed

    companion object {
        fun between(now: Long, then: Long): Elapsed {
            val minutes = ((now - then).coerceAtLeast(0) / 60_000).toInt()
            return when {
                minutes < 1 -> JustNow
                minutes < 60 -> Minutes(minutes)
                minutes < 24 * 60 -> Hours(minutes / 60)
                minutes < 48 * 60 -> Yesterday
                else -> Days(minutes / (24 * 60))
            }
        }
    }
}
