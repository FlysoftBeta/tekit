package app.tekit.dock

import app.tekit.protocol.ForegroundSwitch
import app.tekit.protocol.RecentTask
import app.tekit.ui.LauncherApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DockPresenterTest {
    private val day = 24 * 60 * 60 * 1000L
    private val now = 100 * day

    private fun task(id: Int, packageName: String, at: Long, label: String? = null, base: String? = null) = RecentTask(
        taskId = id,
        packageName = packageName,
        baseActivity = base ?: "$packageName/$packageName.Main",
        topActivity = null,
        label = label,
        lastActiveAt = at,
        running = true,
    )

    private fun use(packageName: String, score: Double, fromDrawer: Boolean = false, at: Long = now) =
        PackageUse(packageName, score, scoredAt = at, lastUsedAt = at, fromDrawer = fromDrawer)

    private val labels = mapOf("com.a" to "Alpha", "com.b" to "Beta", "com.c" to "Gamma", "com.d" to "Delta")

    private fun board(
        tasks: List<RecentTask>,
        history: DockHistory = DockHistory(),
        installed: (String) -> Boolean = { true },
        primaryAppPackage: String? = null,
        floatingTaskIds: Set<Int> = emptySet(),
    ) = DockPresenter.present(
        DockInput(
            tasks = tasks,
            history = history,
            now = now,
            hiddenActivities = setOf("app.tekit/app.tekit.DockActivity", "app.tekit/app.tekit.InstallActivity"),
            appLabel = { labels[it] ?: it },
            installed = installed,
            primaryAppPackage = primaryAppPackage,
            floatingTaskIds = floatingTaskIds,
        ),
    )

    private fun present(
        tasks: List<RecentTask>,
        history: DockHistory = DockHistory(),
        installed: (String) -> Boolean = { true },
    ) = board(tasks, history, installed).cards

    private val List<DockCard>.keys get() = map { it.key }

    @Test
    fun `the covered task has its own shortcut and the one before it is previous`() {
        val board = board(
            listOf(
                task(3, "com.c", at = now - 3000),
                task(1, "com.a", at = now - 1000),
                task(4, "com.d", at = now - 4000),
                task(2, "com.b", at = now - 2000),
            ),
            DockHistory(foreground = "com.a", packages = listOf(use("com.d", 5.0), use("com.c", 1.0))),
        )
        assertEquals("task-1", board.covered?.key)
        assertEquals(DockCardState.Task(listOf(1), running = true), board.covered?.state)
        assertEquals("task-2", board.previous?.key)
        assertEquals(listOf("task-3", "task-4"), board.others.keys)
    }

    @Test
    fun `the shortcut identifies the covered task even when another app provides its top activity`() {
        val board = board(
            listOf(
                task(1, "com.a", at = now - 1000).copy(topActivity = "com.signin/com.signin.Page"),
                task(2, "com.b", at = now - 2000),
            ),
            DockHistory(foreground = "com.signin"),
        )
        assertEquals("task-1", board.covered?.key)
        assertEquals(listOf("task-2"), board.cards.keys)
    }

    @Test
    fun `without a covered task the most recent task is previous`() {
        val board = board(
            listOf(task(1, "com.a", at = now - 1000), task(2, "com.b", at = now - 2000)),
            DockHistory(foreground = "com.launcher"),
        )
        assertNull(board.covered)
        assertEquals("task-1", board.previous?.key)
        assertEquals(listOf("task-2"), board.others.keys)
    }

    @Test
    fun `the primary window takes precedence over the most recent floating task`() {
        val board = board(
            listOf(
                task(1, "com.a", at = now),
                task(2, "com.b", at = now - 1000),
                task(3, "com.a", at = now - 2000),
            ),
            DockHistory(foreground = "com.a"),
            primaryAppPackage = "com.a",
            floatingTaskIds = setOf(1),
        )
        assertEquals("task-3", board.covered?.key)
        assertEquals(listOf("task-1", "task-2"), board.cards.keys)
    }

    @Test
    fun `grid-launched apps without tasks become recent cards among the tasks`() {
        val board = board(
            listOf(task(1, "com.a", at = now - 1000), task(2, "com.b", at = now - 2000), task(3, "com.e", at = now - 9000)),
            DockHistory(
                foreground = "com.a",
                packages = listOf(
                    use("com.a", 1.0, fromDrawer = true),
                    use("com.c", 3.0, fromDrawer = true, at = now - 5000),
                    use("com.d", 9.0),
                ),
            ),
        )
        assertEquals("task-2", board.previous?.key)
        assertEquals(listOf("app-com.c", "task-3"), board.others.keys)
        assertEquals(DockCardState.Recent, board.others[0].state)
        assertEquals("Gamma", board.others[0].title)
    }

    @Test
    fun `pinned apps with a use record compete with grid-launched apps for recent cards`() {
        val board = board(
            emptyList(),
            DockHistory(
                packages = listOf(
                    use("com.a", 1.0, fromDrawer = true, at = now - 3000),
                    use("com.b", 2.0, at = now - 1000),
                    use("com.c", 9.0, at = now - 2000),
                ),
                pinned = listOf("com.b", "com.d"),
            ),
        )
        // com.c is used but neither pinned nor grid-launched; com.d is pinned but unused.
        assertEquals(listOf("app-com.b", "app-com.a"), board.cards.keys)
    }

    @Test
    fun `recent cards skip uninstalled apps and stop at the limit`() {
        val packages = (1..20).map { use("com.r$it", it.toDouble(), fromDrawer = true) }
        val cards = present(emptyList(), DockHistory(packages = packages), installed = { it != "com.r20" })
        assertEquals(DockPresenter.MAX_RECENT_CARDS, cards.size)
        assertEquals("app-com.r19", cards.first().key)
    }

    @Test
    fun `the dock's own task is hidden and the console task is shown`() {
        val cards = present(
            listOf(
                task(1, "app.tekit", at = now - 1000, base = "app.tekit/app.tekit.DockActivity"),
                task(2, "app.tekit", at = now - 2000, base = "app.tekit/app.tekit.SettingsActivity"),
            ),
        )
        assertEquals(listOf("task-2"), cards.keys)
    }

    @Test
    fun `the installer is hidden as both a task root and a task's top activity`() {
        val installer = "app.tekit/app.tekit.InstallActivity"
        val console = "app.tekit/app.tekit.SettingsActivity"
        val cards = present(listOf(
            task(1, "app.tekit", now, base = installer),
            task(2, "app.tekit", now - 1000, base = console).copy(topActivity = installer),
            task(3, "app.tekit", now - 2000, base = console).copy(topActivity = console),
        ))
        assertEquals(listOf("task-3"), cards.keys)
    }

    @Test
    fun `a hidden package gets neither a task card nor a history card`() {
        val board = DockPresenter.present(
            DockInput(
                tasks = listOf(
                    task(1, "com.sprd.engineermode", at = now - 1000),
                    task(2, "com.a", at = now - 2000),
                ),
                history = DockHistory(
                    packages = listOf(
                        use("com.sprd.engineermode", 9.0, fromDrawer = true),
                        use("com.b", 1.0, fromDrawer = true),
                    ),
                ),
                now = now,
                hiddenActivities = emptySet(),
                hiddenPackages = setOf("com.sprd.engineermode"),
                appLabel = { labels[it] ?: it },
                installed = { true },
            ),
        )
        assertEquals(listOf("com.a", "com.b"), board.cards.map { it.packageName })
    }

    @Test
    fun `a task label becomes the title and the app name the subtitle`() {
        val (labelled, plain) = present(
            listOf(task(1, "com.a", at = 2, label = "Report.docx"), task(2, "com.b", at = 1)),
        )
        assertEquals("Report.docx", labelled.title)
        assertEquals("Alpha", labelled.subtitle)
        assertEquals("Beta", plain.title)
        assertNull(plain.subtitle)
    }

    @Test
    fun `a score halves every half-life and each use adds one`() {
        val start = use("com.a", 4.0, at = 0)
        assertEquals(2.0, Frecency.score(start, Frecency.HALF_LIFE_MS), 1e-9)
        val used = Frecency.used(start, Frecency.HALF_LIFE_MS)
        assertEquals(3.0, used.score, 1e-9)
        assertEquals(Frecency.HALF_LIFE_MS, used.scoredAt)
        val late = Frecency.used(used, 0)
        assertEquals(3.5, late.score, 1e-9)
        assertEquals(Frecency.HALF_LIFE_MS, late.lastUsedAt)
    }

    @Test
    fun `only switches to a task's root package count and repeats are folded`() {
        val history = DockHistory(foreground = "com.a", packages = listOf(use("com.a", 1.0, at = 0)))
        val ingested = Frecency.ingest(
            history,
            until = 500,
            switches = listOf(
                ForegroundSwitch("com.a", 100),
                ForegroundSwitch("com.picker", 200),
                ForegroundSwitch("com.a", 300),
                ForegroundSwitch("com.b", 400),
            ),
            taskRoots = setOf("com.a", "com.b"),
        )
        val uses = ingested.packages.associateBy { it.packageName }
        assertEquals(setOf("com.a", "com.b"), uses.keys)
        assertEquals(2.0, uses.getValue("com.a").score, 1e-6)
        assertEquals(1.0, uses.getValue("com.b").score, 1e-9)
        assertEquals(false, uses.getValue("com.b").fromDrawer)
        assertEquals("com.b", ingested.foreground)
        assertEquals(500L, ingested.usageUntil)
    }

    @Test
    fun `apps unused past the forget age or uninstalled are pruned`() {
        val history = DockHistory(
            packages = listOf(
                use("com.a", 50.0, at = now - Frecency.FORGET_AFTER_MS - 1),
                use("com.b", 0.0, fromDrawer = true, at = now - day),
                use("com.c", 1.0, at = now),
            ),
        )
        val pruned = Frecency.prune(history, now) { it != "com.c" }
        assertEquals(listOf("com.b"), pruned.packages.map { it.packageName })
    }

    @Test
    fun `a grid launch marks the app without counting a use`() {
        val marked = Frecency.launchedFromDrawer(DockHistory(packages = listOf(use("com.a", 2.0, at = 0))), "com.a", now)
        val use = marked.packages.single()
        assertTrue(use.fromDrawer)
        assertEquals(2.0, use.score, 1e-9)
        assertEquals(now, use.lastUsedAt)
        val fresh = Frecency.launchedFromDrawer(DockHistory(), "com.b", now).packages.single()
        assertEquals(PackageUse("com.b", 0.0, now, now, fromDrawer = true), fresh)
    }

    @Test
    fun `elapsed time is worded in steps`() {
        val minute = 60_000L
        val now = 1_000 * minute
        assertEquals(Elapsed.JustNow, Elapsed.between(now, now - 30_000))
        assertEquals(Elapsed.JustNow, Elapsed.between(now, now + minute))
        assertEquals(Elapsed.Minutes(5), Elapsed.between(now, now - 5 * minute))
        assertEquals(Elapsed.Hours(3), Elapsed.between(now, now - 200 * minute))
        assertEquals(Elapsed.Yesterday, Elapsed.between(now, now - 30 * 60 * minute))
        assertEquals(Elapsed.Days(3), Elapsed.between(now, now - 3 * 24 * 60 * minute))
    }

    @Test
    fun `a millisecond of decay does not rebuild the board`() {
        fun boardAt(at: Long) = DockPresenter.present(
            DockInput(
                tasks = listOf(task(1, "com.a", at = now - 1000)),
                history = DockHistory(packages = listOf(use("com.a", 3.0))),
                now = at,
                hiddenActivities = setOf("app.tekit/app.tekit.DockActivity"),
                appLabel = { labels[it] ?: it },
                installed = { true },
            ),
        )

        assertEquals(boardAt(now), boardAt(now + 1))
    }

    private fun app(packageName: String, label: String) = LauncherApp(packageName, label, icon = null, own = false)

    @Test
    fun `pinned apps keep pin order and the others follow frecency then label`() {
        val apps = listOf(app("com.a", "Alpha"), app("com.b", "beta"), app("com.c", "Gamma"), app("com.d", "Delta"))
        val history = DockHistory(
            packages = listOf(use("com.c", 2.0), use("com.d", 9.0)),
            pinned = listOf("com.d", "com.gone"),
        )
        val grid = AppGrid.arrange(apps, history, now)
        assertEquals(listOf("com.d"), grid.pinned.map { it.packageName })
        assertEquals(listOf("com.c", "com.a", "com.b"), grid.others.map { it.packageName })
    }

    @Test
    fun `pins append, unpin and leave with their package`() {
        val history = DockHistory(pinned = listOf("com.a")).withPin("com.b", true).withPin("com.a", true)
        assertEquals(listOf("com.b", "com.a"), history.pinned)
        assertEquals(listOf("com.b"), history.withPin("com.a", false).pinned)
        assertEquals(listOf("com.a"), Frecency.prune(history, now) { it == "com.a" }.pinned)
    }

    @Test
    fun `the Bluetooth shortcut keeps its pin without a package`() {
        val history = DockHistory(pinned = listOf("com.gone", BLUETOOTH_SHORTCUT))
        assertEquals(listOf(BLUETOOTH_SHORTCUT), Frecency.prune(history, now) { false }.pinned)
    }

    @Test
    fun `a version 1 history without pinned keeps the console pin`() {
        val original = """{"version":1,"usageUntil":5,"foreground":"com.a","packages":[{"packageName":"com.a",""" +
            """"score":1.0,"scoredAt":4,"lastUsedAt":4,"fromDrawer":true}]}"""
        val stored = DockHistoryCodec.decode(original)
        stored as StoredDockHistory.Current
        assertEquals(
            DockHistory(
                usageUntil = 5,
                foreground = "com.a",
                packages = listOf(PackageUse("com.a", 1.0, 4, 4, fromDrawer = true)),
                pinned = listOf("app.tekit"),
            ),
            stored.value,
        )
    }
}
