package app.tekit.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineerModeAutomatorTest {
    private class FakeNode(
        override var text: String? = null,
        override var className: String? = null,
        override var viewId: String? = null,
        override var editable: Boolean = false,
        override var clickable: Boolean = false,
        override var selected: Boolean = false,
        override var bounds: NodeBounds? = null,
        private val onClick: (() -> Unit)? = null,
        private val onSetText: ((FakeNode, String) -> Boolean)? = null,
    ) : UiNode {
        private val children = mutableListOf<FakeNode>()
        private var parentNode: FakeNode? = null

        override val contentDescription: String?
            get() = null

        override val childCount: Int
            get() = children.size

        override fun child(index: Int): UiNode? = children.getOrNull(index)

        override fun parent(): UiNode? = parentNode

        override fun refresh(): Boolean = true

        override fun click(): Boolean {
            if (!clickable) return false
            onClick?.invoke()
            return true
        }

        override fun focus(): Boolean = true

        override fun setText(value: String): Boolean {
            val action = onSetText
            if (action == null) {
                text = value
                return true
            }
            return action(this, value)
        }

        fun add(child: FakeNode): FakeNode {
            child.parentNode = this
            children += child
            return this
        }
    }

    private class FakeWindowSource : WindowSource {
        var root: UiNode? = null
        var homeResult = true
        var homePressed = false
        var tapResult = true
        val taps = mutableListOf<Pair<Int, Int>>()

        override fun window(): UiNode? = root

        override fun pressHome(): Boolean {
            homePressed = true
            return homeResult
        }

        override fun tap(x: Int, y: Int): Boolean {
            taps += x to y
            return tapResult
        }
    }

    private fun commandPage(
        label: String = "START",
        onStart: () -> Unit = {},
        onSetText: ((FakeNode, String) -> Boolean)? = null,
    ): FakeNode {
        val root = FakeNode()
        root.add(
            FakeNode(
                className = "android.widget.EditText",
                editable = true,
                viewId = FIELD_ID,
                onSetText = onSetText,
            ),
        )
        root.add(
            FakeNode(
                text = label,
                viewId = START_ID,
                clickable = true,
                onClick = onStart,
            ),
        )
        return root
    }

    private fun togglingCommandPage(initialLabel: String): Pair<FakeNode, FakeNode> {
        val root = FakeNode()
        val field = FakeNode(
            className = "android.widget.EditText",
            editable = true,
            viewId = FIELD_ID,
        )
        lateinit var button: FakeNode
        button = FakeNode(
            text = initialLabel,
            viewId = START_ID,
            clickable = true,
            onClick = { button.text = if (button.text == "END") "START" else "END" },
        )
        root.add(field)
        root.add(button)
        return root to button
    }

    private fun debugTab(
        clickable: Boolean = true,
        bounds: NodeBounds? = null,
        onClick: () -> Unit = {},
    ): FakeNode {
        val tab = FakeNode(
            className = "android.support.v7.app.ActionBar\$Tab",
            clickable = clickable,
            bounds = bounds,
            onClick = onClick,
        )
        tab.add(FakeNode(text = "DEBUG&LOG"))
        return tab
    }

    private fun adbShellRow(
        clickable: Boolean = true,
        bounds: NodeBounds? = null,
        onClick: () -> Unit = {},
    ): FakeNode {
        val row = FakeNode(
            viewId = ROW_ID,
            clickable = clickable,
            bounds = bounds,
            onClick = onClick,
        )
        val relative = FakeNode(viewId = "com.sprd.engineermode:id/relativeLayout")
        relative.add(FakeNode(text = "Adb shell", viewId = TEXT_ID))
        row.add(relative)
        return row
    }

    @Test
    fun usesTheCommandPageWhenItIsAlreadyVisible() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "/system/bin/sh /sdcard/tekit/command.sh")
        val root = commandPage()
        source.root = root

        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals(Step.COMMAND, automator.tick())
        assertEquals("/system/bin/sh /sdcard/tekit/command.sh", root.child(0)?.text)
    }

    @Test
    fun clicksTheDebugTabAndThenTheAdbShellRow() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        var tabClicks = 0
        var rowClicks = 0
        val root = FakeNode()
        root.add(debugTab(onClick = { tabClicks++ }))
        source.root = root

        // No row yet: the tab is the only way forward.
        assertEquals(Step.OPENING, automator.tick())
        assertEquals(1, tabClicks)

        // The row is visible, so the page is already right; it still has to be opened.
        root.add(adbShellRow(onClick = { rowClicks++ }))
        assertEquals(Step.DEBUG_LOG, automator.tick())
        assertEquals(0, rowClicks)
        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals(1, rowClicks)

        source.root = commandPage()
        assertEquals(Step.COMMAND, automator.tick())
        assertEquals(Step.DONE, automator.tick())
    }

    @Test
    fun endsTheRunningEndCommandThroughTheStateMachineBeforeSubmitting() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        val (root, button) = togglingCommandPage("END")
        source.root = root

        // The page is already open; nothing has been clicked or typed yet.
        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals("END", button.text)
        assertNull(root.child(0)?.text)

        // END is clicked once to finish the previous command; the text is not entered yet.
        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals("START", button.text)
        assertNull(root.child(0)?.text)

        // START is now idle, so the text is entered and the command step is next.
        assertEquals(Step.COMMAND, automator.tick())
        assertEquals("sh boot", root.child(0)?.text)

        // The one submit click starts the command and Home leaves the page.
        assertEquals(Step.DONE, automator.tick())
        assertEquals("END", button.text)
        assertTrue(source.homePressed)
        assertEquals(Step.DONE, automator.tick())
    }

    @Test
    fun retriesSetTextUntilTheReadbackMatches() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        var attempts = 0
        source.root = commandPage(
            onSetText = { node, value ->
                attempts++
                node.text = if (attempts == 1) "garbled" else value
                true
            },
        )

        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals(Step.COMMAND, automator.tick())
        assertEquals("sh boot", source.root?.child(0)?.text)
        assertEquals(2, attempts)
    }

    @Test
    fun fallsBackToGrowingTheTextWhenLongSetTextIsIgnored() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        var attempts = 0
        source.root = commandPage(
            onSetText = { node, value ->
                attempts++
                node.text = if (attempts <= 3) "garbled" else value
                true
            },
        )

        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals(Step.COMMAND, automator.tick())
        assertEquals("sh boot", source.root?.child(0)?.text)
        assertEquals(3 + "sh boot".length, attempts)
    }

    @Test
    fun pressesStartThenHomeBeforeReportingDone() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        var startClicks = 0
        source.root = commandPage(onStart = { startClicks++ })

        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals(Step.COMMAND, automator.tick())
        assertEquals(Step.DONE, automator.tick())
        assertEquals(1, startClicks)
        assertTrue(source.homePressed)
    }

    @Test
    fun reportsFailureWhenHomeCannotBePressed() {
        val source = FakeWindowSource().apply { homeResult = false }
        val automator = EngineerModeAutomator(source, "sh boot")
        source.root = commandPage()

        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals(Step.COMMAND, automator.tick())
        assertEquals(Step.FAILED, automator.tick())
        assertNotNull(automator.failure)
        assertEquals(Step.FAILED, automator.tick())
    }

    @Test
    fun tapsTheAdbShellRowWhenClickingItFails() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        val root = FakeNode()
        root.add(adbShellRow(clickable = false, bounds = NodeBounds(10, 300, 110, 350)))
        source.root = root

        assertEquals(Step.DEBUG_LOG, automator.tick())
        assertEquals(Step.ADB_SHELL, automator.tick())
        assertEquals(listOf(60 to 325), source.taps)
    }

    @Test
    fun tapsTheDebugTabWhenClickingItFails() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        val root = FakeNode()
        root.add(debugTab(clickable = false, bounds = NodeBounds(0, 0, 200, 100)))
        source.root = root

        assertEquals(Step.OPENING, automator.tick())
        assertEquals(listOf(100 to 50), source.taps)
    }

    @Test
    fun doesNotSearchDeeperThanTheDepthLimit() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        val root = FakeNode()
        var current = root
        repeat(40) {
            val child = FakeNode()
            current.add(child)
            current = child
        }
        current.add(FakeNode(className = "android.widget.EditText", editable = true, viewId = FIELD_ID))
        source.root = root

        assertEquals(Step.OPENING, automator.tick())
        assertEquals(Step.OPENING, automator.tick())
    }

    @Test
    fun doesNotSearchPastTheNodeLimit() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        val root = FakeNode()
        repeat(600) { index -> root.add(FakeNode(text = "row $index")) }
        root.add(FakeNode(className = "android.widget.EditText", editable = true, viewId = FIELD_ID))
        source.root = root

        assertEquals(Step.OPENING, automator.tick())
    }

    @Test
    fun waitsForTheWindowBeforeAdvancing() {
        val source = FakeWindowSource()
        val automator = EngineerModeAutomator(source, "sh boot")

        assertEquals(Step.OPENING, automator.tick())
        assertEquals(Step.OPENING, automator.tick())
    }

    private companion object {
        const val FIELD_ID = "com.sprd.engineermode:id/adb_shell_cmd1"
        const val START_ID = "com.sprd.engineermode:id/start_btn1"
        const val TEXT_ID = "com.sprd.engineermode:id/text_layout"
        const val ROW_ID = "com.sprd.engineermode:id/linearLayout"
    }
}
