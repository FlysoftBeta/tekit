package app.tekit.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineerModeAutomatorTest {
    private class FakeNode(
        override var text: String? = null,
        override var contentDescription: String? = null,
        override var className: String? = null,
        override var viewId: String? = null,
        override var bounds: String? = null,
        override var editable: Boolean = false,
        override var clickable: Boolean = false,
        override var scrollable: Boolean = false,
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
        var tapped: Pair<Int, Int>? = null

        override fun activeRoot(): UiNode? = root

        override fun pressHome(): Boolean {
            homePressed = true
            return true
        }

        override fun tap(x: Int, y: Int): Boolean {
            tapped = x to y
            return true
        }
    }

    private fun clickable(text: String, action: () -> Unit = {}): FakeNode =
        FakeNode(text = text, clickable = true, clickAction = action)

    @Test
    fun walksThroughTheEngineeringModeScreens() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh /data/local/tmp/tekit/current/teksystemd boot")

        automator.start()

        val debug = clickable("DEBUG&LOG") { source.root = debugRoot(source) }
        source.root = FakeNode(className = "android.widget.FrameLayout").add(debug)
        assertEquals(ActivationStep.DEBUG_LOG, automator.tick().step)

        val shell = clickable("Adb Shell") { source.root = shellRoot(source) }
        source.root = FakeNode().add(shell)
        assertEquals(ActivationStep.ADB_SHELL, automator.tick().step)

        val field = FakeNode(className = "android.widget.EditText", editable = true)
        source.root = FakeNode().add(field)
        assertEquals(ActivationStep.COMMAND, automator.tick().step)
        assertEquals("sh /data/local/tmp/tekit/current/teksystemd boot", field.text)

        val start = clickable("START") {}
        source.root = FakeNode().add(start)
        assertEquals(ActivationStep.DONE, automator.tick().step)
        assertTrue(source.homePressed)
    }

    private fun debugRoot(source: FakeSource): FakeNode {
        val root = FakeNode()
        val shell = clickable("Adb Shell") { source.root = shellRoot(source) }
        root.add(shell)
        return root
    }

    private fun shellRoot(source: FakeSource): FakeNode {
        val root = FakeNode()
        root.add(FakeNode(className = "android.widget.EditText", editable = true))
        return root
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
        source.root = FakeNode().add(field)

        // Skip the first two screens.
        automator.tick() // OPENING with no root: stays
        val debug = clickable("DEBUG&LOG") {}
        source.root = FakeNode().add(debug)
        automator.tick() // -> DEBUG_LOG
        val shell = clickable("Adb Shell") {}
        source.root = FakeNode().add(shell).add(field)
        automator.tick() // -> ADB_SHELL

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

        source.root = FakeNode().add(clickable("DEBUG&LOG"))
        automator.tick() // -> DEBUG_LOG
        source.root = FakeNode().add(FakeNode(text = "Adb shell", tapPointValue = 10 to 10))
        automator.tick() // -> ADB_SHELL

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
    fun tapsANonClickableListRowAtItsCentre() {
        val source = FakeSource()
        val automator = EngineerModeAutomator(source, "sh boot")
        automator.start()

        val debug = clickable("DEBUG&LOG")
        source.root = FakeNode().add(debug)
        automator.tick() // -> DEBUG_LOG

        // The real engineering mode exposes "Adb shell" as a non-clickable TextView inside a
        // non-clickable LinearLayout; only touch injection triggers the ListView item click.
        val row = FakeNode(text = "Adb shell", bounds = "[32,311][180,360]", tapPointValue = 106 to 335)
        source.root = FakeNode().add(row)
        assertEquals(ActivationStep.ADB_SHELL, automator.tick().step)
        assertEquals(106 to 335, source.tapped)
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

    @Test
    fun dumpDescribesTheVisibleTreeAndLabels() {
        val field = FakeNode(
            className = "android.widget.EditText",
            editable = true,
            viewId = "com.sprd.engineermode:id/command",
            bounds = "[0,100][1080,160]",
        )
        val shell = FakeNode(text = "Adb Shell", clickable = true, bounds = "[0,0][1080,100]")
        val root = FakeNode(className = "android.widget.FrameLayout")
        root.add(shell).add(field)

        val xml = UiTreeDump.dump(root)
        assertTrue(xml.contains("text=\"Adb Shell\""))
        assertTrue(xml.contains("editable=\"true\""))
        assertTrue(xml.contains("com.sprd.engineermode:id/command"))
        assertTrue(UiTreeDump.labels(root).contains("Adb Shell"))
        assertFalse(UiTreeDump.labels(root).isEmpty())
    }
}
