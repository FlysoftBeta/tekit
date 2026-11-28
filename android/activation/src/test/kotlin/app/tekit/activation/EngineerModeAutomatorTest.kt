package app.tekit.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineerModeAutomatorTest {
    private class FakeNode(
        override var text: String? = null,
        override var contentDescription: String? = null,
        override var className: String? = null,
        override var viewId: String? = null,
        override var editable: Boolean = false,
        override var clickable: Boolean = false,
        override var scrollable: Boolean = false,
        override var selected: Boolean = false,
        private val tapPointValue: Pair<Int, Int>? = null,
        private val clickAction: (() -> Unit)? = null,
        private val setTextAction: ((FakeNode, String) -> Boolean)? = null,
    ) : UiNode {
        val children = mutableListOf<FakeNode>()
        private var parentNode: FakeNode? = null

        override val childCount: Int
            get() = children.size

        override fun child(index: Int): UiNode? = children.getOrNull(index)

        override fun parent(): UiNode? = parentNode

        override fun refresh(): Boolean = true

        override fun click(): Boolean {
            if (!clickable) return false
            clickAction?.invoke()
            return true
        }

        override fun focus(): Boolean = true

        override fun tapPoint(): Pair<Int, Int>? = tapPointValue

        override fun setText(value: String): Boolean {
            val action = setTextAction
            if (action != null) return action(this, value)
            text = value
            return true
        }

        fun add(child: FakeNode): FakeNode {
            child.parentNode = this
            children += child
            return this
        }
    }

    private class FakeSource : RootSource {
        var root: FakeNode? = null
        var homePressed = false
        var taps = mutableListOf<Pair<Int, Int>>()

        override fun activeRoot(): UiNode? = root

        override fun pressHome(): Boolean {
            homePressed = true
            return true
        }

        override fun tap(x: Int, y: Int): Boolean {
            taps += x to y
            return true
        }
    }

    private fun clickable(text: String, action: () -> Unit = {}): FakeNode =
        FakeNode(text = text, clickable = true, clickAction = action)

    private fun debugTab(selected: Boolean): FakeNode = FakeNode(
        text = "DEBUG&LOG",
        clickable = true,
        selected = selected,
    )

    private fun shellRow(): FakeNode =
        FakeNode(text = "Adb shell", tapPointValue = 106 to 335)

    private fun debugRoot(selected: Boolean, withRow: Boolean = true): FakeNode {
        val root = FakeNode()
        root.add(debugTab(selected))
        if (withRow) root.add(shellRow())
        return root
    }

    private fun shellPageRoot(): FakeNode {
        val root = FakeNode()
        root.add(FakeNode(className = "android.widget.EditText", editable = true, viewId = "com.sprd.engineermode:id/adb_shell_cmd1"))
        val start = clickable("START")
        start.viewId = "com.sprd.engineermode:id/start_btn1"
        root.add(start)
        return root
    }

    /** Adb shell page whose START/END button flips its label on every click. */
    private fun togglingShellPage(initialLabel: String): Pair<FakeNode, FakeNode> {
        lateinit var button: FakeNode
        button = FakeNode(
            text = initialLabel,
            clickable = true,
            clickAction = { button.text = if (button.text == "END") "START" else "END" },
        )
        button.viewId = "com.sprd.engineermode:id/start_btn1"
        val root = FakeNode()
        root.add(FakeNode(className = "android.widget.EditText", editable = true, viewId = "com.sprd.engineermode:id/adb_shell_cmd1"))
        root.add(button)
        return root to button
    }

    @Test
    fun stopsTheRunningCommandBeforeEnteringTheCommand() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()
        val (root, button) = togglingShellPage("END")
        source.root = root

        // The command field is visible, so OPENING jumps straight to ADB_SHELL.
        assertEquals(ActivationStep.ADB_SHELL, automator.tick().step)

        // A command left running by an earlier activation is ended first; the field stays empty
        // until the button reads START again.
        val ending = automator.tick()
        assertEquals(ActivationStep.ADB_SHELL, ending.step)
        assertEquals("ending the command that is still running", ending.message)
        assertEquals("START", button.text)
        assertEquals(null, root.child(0)?.text)

        assertEquals(ActivationStep.COMMAND, automator.tick().step)
        assertEquals("sh boot", root.child(0)?.text)
        assertEquals(ActivationStep.DONE, automator.tick().step)
        assertTrue(source.homePressed)
    }

    @Test
    fun stopsTheCommandAgainWhenItIsStillRunningAtTheStartPress() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()
        val (root, button) = togglingShellPage("START")
        source.root = root
        assertEquals(ActivationStep.ADB_SHELL, automator.tick().step)
        assertEquals(ActivationStep.COMMAND, automator.tick().step)

        // The command started between entering the text and the press; end it, enter the command
        // again and press START.
        button.text = "END"
        val ending = automator.tick()
        assertEquals(ActivationStep.ADB_SHELL, ending.step)
        assertEquals("ending the command that is still running", ending.message)
        assertEquals(ActivationStep.COMMAND, automator.tick().step)
        assertEquals(ActivationStep.DONE, automator.tick().step)
        assertTrue(source.homePressed)
    }

    @Test
    fun walksThroughTheEngineeringModeScreens() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh /data/local/tmp/tekit/current/teksystemd boot")
        automator.start()

        // OPENING: the DEBUG&LOG content is not visible yet; the step stays until the tab is
        // selected and the Adb shell row is actually on screen.
        source.root = debugRoot(selected = false)
        assertEquals(ActivationStep.OPENING_ENGINEER_MODE, automator.tick().step)
        source.root = debugRoot(selected = true)
        assertEquals(ActivationStep.DEBUG_LOG, automator.tick().step)

        // DEBUG_LOG: the row is not clickable, so a tap is injected; the step only advances once the
        // Adb shell page marker is visible.
        assertEquals(ActivationStep.DEBUG_LOG, automator.tick().step)
        assertEquals(listOf(106 to 335), source.taps)
        source.root = shellPageRoot()
        assertEquals(ActivationStep.ADB_SHELL, automator.tick().step)

        val field = source.root!!.child(0) as FakeNode
        assertEquals(ActivationStep.COMMAND, automator.tick().step)
        assertEquals("sh /data/local/tmp/tekit/current/teksystemd boot", field.text)

        assertEquals(ActivationStep.DONE, automator.tick().step)
        assertTrue(source.homePressed)
    }

    @Test
    fun reselectsTheTabInsteadOfTappingARowOnAnotherTab() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()

        // The activity restored CONNECTIVITY; the DEBUG&LOG row may exist elsewhere but must not be
        // tapped until our tab reports selected.
        source.root = fakePage(selected = false)
        assertEquals(ActivationStep.OPENING_ENGINEER_MODE, automator.tick().step)
        assertEquals(ActivationStep.OPENING_ENGINEER_MODE, automator.tick().step)
        assertTrue(source.taps.isEmpty())

        source.root = debugRoot(selected = true)
        assertEquals(ActivationStep.DEBUG_LOG, automator.tick().step)

        // A tap that does not open the page keeps the step and is retried.
        assertEquals(ActivationStep.DEBUG_LOG, automator.tick().step)
        assertEquals(ActivationStep.DEBUG_LOG, automator.tick().step)
        assertEquals(2, source.taps.size)
    }

    private fun fakePage(selected: Boolean): FakeNode {
        val root = FakeNode()
        root.add(debugTab(selected))
        root.add(FakeNode(text = "CONNECTIVITY", clickable = true, selected = !selected))
        root.add(shellRow())
        root.add(FakeNode(text = "Wifi"))
        return root
    }

    @Test
    fun fallsBackWhenThePlatformDoesNotExposeTabSelection() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()

        // Only the DEBUG tab node exists; the platform reports it unselected even for the active
        // tab. The row itself decides after one tab click.
        source.root = debugRoot(selected = false)
        assertEquals(ActivationStep.OPENING_ENGINEER_MODE, automator.tick().step)
        assertEquals(ActivationStep.DEBUG_LOG, automator.tick().step)
    }

    @Test
    fun commandFieldIsRetriedUntilReadbackMatches() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()

        var attempts = 0
        val field = FakeNode(
            className = "android.widget.EditText",
            editable = true,
            viewId = "com.sprd.engineermode:id/adb_shell_cmd1",
            setTextAction = { node, value ->
                attempts++
                if (attempts < 2) {
                    node.text = "garbled"
                    true
                } else {
                    node.text = value
                    true
                }
            },
        )
        val root = FakeNode()
        root.add(field)
        source.root = root
        // OPENING sees the field first and jumps straight to ADB_SHELL.
        assertEquals(ActivationStep.ADB_SHELL, automator.tick().step)

        val progress = automator.tick()
        assertEquals(ActivationStep.COMMAND, progress.step)
        assertEquals("sh boot", field.text)
        assertTrue(attempts >= 2)
    }

    @Test
    fun usesTheFirstCommandRowIdsWhenSeveralRowsExist() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()

        var enteredRow = ""
        fun field(id: String, row: String) = FakeNode(
            className = "android.widget.EditText",
            editable = true,
            viewId = "com.sprd.engineermode:id/$id",
            setTextAction = { node, value ->
                node.text = value
                enteredRow = row
                true
            },
        )
        var clickedRow = ""
        val start2 = clickable("START") { clickedRow = "start_btn2" }
        start2.viewId = "com.sprd.engineermode:id/start_btn2"
        val start1 = clickable("START") { clickedRow = "start_btn1" }
        start1.viewId = "com.sprd.engineermode:id/start_btn1"
        val root = FakeNode()
        root.add(field("adb_shell_cmd2", "cmd2"))
        root.add(start2)
        root.add(field("adb_shell_cmd1", "cmd1"))
        root.add(start1)
        source.root = root

        assertEquals(ActivationStep.ADB_SHELL, automator.tick().step)
        assertEquals(ActivationStep.COMMAND, automator.tick().step)
        assertEquals("cmd1", enteredRow)
        assertEquals(ActivationStep.DONE, automator.tick().step)
        assertEquals("start_btn1", clickedRow)
        assertTrue(source.homePressed)
    }

    @Test
    fun doesNotMatchTheGenericDebugWord() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()
        source.root = FakeNode().add(clickable("Debug settings"))
        assertEquals(ActivationStep.OPENING_ENGINEER_MODE, automator.tick().step)
    }

    @Test
    fun missingWindowKeepsTheCurrentStep() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()
        val progress = automator.tick()
        assertEquals(ActivationStep.OPENING_ENGINEER_MODE, progress.step)
        assertEquals("waiting for the engineering-mode window", progress.message)
    }

    @Test
    fun failStopsTheAutomator() {
        val automator = EngineerModeAutomator(FakeSource(), "sh boot")
        automator.start()
        automator.fail("engineer mode is missing")
        assertEquals(ActivationStep.FAILED, automator.tick().step)
    }
}
