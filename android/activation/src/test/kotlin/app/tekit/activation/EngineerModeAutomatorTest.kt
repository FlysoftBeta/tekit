package app.tekit.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineerModeAutomatorTest {
    private class FakeNode(
        override var text: String? = null,
        override var contentDescription: String? = null,
        override var className: String? = null,
        override var editable: Boolean = false,
        override var clickable: Boolean = false,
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

        override fun activeRoot(): UiNode? = root

        override fun pressHome(): Boolean {
            homePressed = true
            return true
        }
    }

    private fun clickable(text: String, action: () -> Unit): FakeNode =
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
