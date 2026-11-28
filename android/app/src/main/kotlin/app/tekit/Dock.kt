package app.tekit

import app.tekit.protocol.RecentTask

/**
 * One card of the dock. A card names the tasks it stands for: tapping it brings [taskIds]'s first
 * task to the front, dismissing it removes all of them. The default presentation has one task per
 * card; app adaptations may fold several tasks into one card.
 */
internal data class DockCard(
    val key: String,
    val packageName: String,
    /** Flattened component whose icon the card shows; null means the application icon. */
    val component: String?,
    val title: String,
    /** The application label, shown under [title] when the two differ. */
    val subtitle: String?,
    val taskIds: List<Int>,
    /** `TaskDescription` primary color (ARGB) or 0 for the theme accent. */
    val color: Int,
    val lastActiveAt: Long,
    val running: Boolean,
)

/**
 * Turns the raw system recents list into dock cards. The work is split per package so an app
 * adaptation (hiding an app's trivial activities, merging its documents into one card) only has to
 * replace [presentPackage] for that package; cards are ordered by recency afterwards.
 */
internal object DockPresenter {
    fun present(tasks: List<RecentTask>, ownPackage: String, appLabel: (String) -> String): List<DockCard> =
        tasks
            .filter { it.packageName != ownPackage }
            .groupBy { it.packageName }
            .flatMap { (packageName, group) -> presentPackage(group, appLabel(packageName)) }
            .sortedByDescending { it.lastActiveAt }

    /** Default presentation: every task is its own card. */
    private fun presentPackage(tasks: List<RecentTask>, appLabel: String): List<DockCard> = tasks.map { task ->
        val title = task.label ?: appLabel
        DockCard(
            key = "task-${task.taskId}",
            packageName = task.packageName,
            component = task.baseActivity,
            title = title,
            subtitle = appLabel.takeIf { it != title },
            taskIds = listOf(task.taskId),
            color = task.color,
            lastActiveAt = task.lastActiveAt,
            running = task.running,
        )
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
