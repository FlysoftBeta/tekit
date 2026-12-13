package app.tekit.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineerModeSessionTest {
    private enum class Page {
        HOME,
        TABS,
        ROWS,
        COMMAND,
    }

    private class FakeNode(
        override var text: String? = null,
        override var contentDescription: String? = null,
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

    /**
     * Rebuilds the window from [page] on every read, so a click changes what the next read sees.
     * A started command stays `END` for [finishAfterReads] reads, then reports output.
     */
    private class FakeSource : WindowSource {
        var page = Page.TABS
        var reportIds = true
        var running = false
        var finishAfterReads: Int? = 1
        var homeResult = true
        var homePressed = false
        var fieldText: String? = null
        var sawRunningPage = false
        val events = mutableListOf<String>()
        private var output: String? = null
        private var armed = false
        private var runningReads = 0

        override fun window(): UiNode = when (page) {
            Page.HOME -> FakeNode(text = "Home")
            Page.TABS -> FakeNode().apply { add(tab()) }
            Page.ROWS -> FakeNode().apply {
                add(tab())
                add(row())
            }
            Page.COMMAND -> commandPage()
        }

        override fun pressHome(): Boolean {
            homePressed = true
            return homeResult
        }

        override fun tap(x: Int, y: Int): Boolean = true

        private fun id(name: String): String? = if (reportIds) "$PACKAGE:id/$name" else null

        private fun tab(): FakeNode {
            val tab = FakeNode(
                className = "android.support.v7.app.ActionBar\$Tab",
                clickable = true,
                onClick = {
                    events += "tab"
                    page = Page.ROWS
                },
            )
            tab.add(FakeNode(text = "DEBUG&LOG"))
            return tab
        }

        private fun row(): FakeNode {
            val row = FakeNode(
                viewId = id("linearLayout"),
                clickable = true,
                onClick = {
                    events += "row"
                    page = Page.COMMAND
                },
            )
            val relative = FakeNode(viewId = id("relativeLayout"))
            relative.add(FakeNode(text = "Adb shell", viewId = id("text_layout")))
            row.add(relative)
            return row
        }

        private fun commandPage(): FakeNode {
            if (running) sawRunningPage = true
            finishRun()
            val root = FakeNode()
            root.add(
                FakeNode(
                    className = "android.widget.EditText",
                    editable = true,
                    viewId = id("adb_shell_cmd1"),
                    onSetText = { node, value ->
                        events += "text"
                        fieldText = value
                        node.text = value
                        true
                    },
                ),
            )
            root.add(
                FakeNode(
                    text = if (running) "END" else "START",
                    viewId = id("start_btn1"),
                    clickable = true,
                    onClick = ::toggle,
                ),
            )
            output?.let { root.add(FakeNode(text = it)) }
            return root
        }

        private fun finishRun() {
            if (!running || !armed) return
            val finish = finishAfterReads ?: return
            runningReads++
            if (runningReads < finish) return
            running = false
            armed = false
            output = "result of the command"
        }

        private fun toggle() {
            if (running) {
                events += "end"
                running = false
                armed = false
                runningReads = 0
                return
            }
            events += "start"
            running = true
            armed = true
            runningReads = 0
        }

        private companion object {
            const val PACKAGE = "com.sprd.engineermode"
        }
    }

    @Test
    fun opensTheCommandPageThroughTheTabAndTheRow() {
        val source = FakeSource()
        val session = EngineerModeSession(source)

        assertTrue(session.open())
        assertEquals(Page.COMMAND, source.page)
        assertEquals(listOf("tab", "row"), source.events)
    }

    @Test
    fun keepsTheCurrentCommandPageInsteadOfNavigating() {
        val source = FakeSource().apply { page = Page.COMMAND }
        val session = EngineerModeSession(source)

        assertTrue(session.open())
        assertTrue(source.events.isEmpty())
    }

    @Test
    fun runsOneCommandAndCapturesTheOutput() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            finishAfterReads = 2
        }
        val session = EngineerModeSession(source)

        val result = session.run("sh /data/local/tmp/tekit/start")

        assertTrue(result.completed)
        assertNull(result.failure)
        assertEquals("sh /data/local/tmp/tekit/start", result.command)
        assertEquals("sh /data/local/tmp/tekit/start", source.fieldText)
        assertEquals(listOf("text", "start"), source.events)
        assertTrue(source.sawRunningPage)
        assertTrue(result.output.contains("result of the command"))
        assertFalse(source.homePressed)
    }

    @Test
    fun endsARunningCommandBeforeEnteringTheNextOne() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            running = true
        }
        val session = EngineerModeSession(source)

        val result = session.run("sh boot")

        assertTrue(result.completed)
        assertEquals("sh boot", source.fieldText)
        assertEquals(listOf("end", "text", "start"), source.events)
    }

    @Test
    fun reportsATimeoutWhenTheCommandStaysEnd() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            finishAfterReads = null
        }
        val session = EngineerModeSession(source, timeoutMs = 150L)

        val result = session.run("sh boot")

        assertFalse(result.completed)
        assertNotNull(result.failure)
        assertTrue(source.sawRunningPage)
    }

    @Test
    fun failsOpenWhenTheTreeReportsNoViewIds() {
        val source = FakeSource().apply {
            page = Page.ROWS
            reportIds = false
        }
        val session = EngineerModeSession(source, timeoutMs = 100L)

        assertFalse(session.open())
    }

    @Test
    fun failsTheCommandOnTheWrongPage() {
        val source = FakeSource().apply { page = Page.HOME }
        val session = EngineerModeSession(source)

        val result = session.run("sh boot")

        assertFalse(result.completed)
        assertNotNull(result.failure)
        assertEquals("", result.output)
        assertTrue(source.events.isEmpty())
        assertFalse(source.homePressed)
    }

    @Test
    fun closesWithoutPressingHomeAndReleasesTheSource() {
        val source = FakeSource().apply { page = Page.COMMAND }
        val session = EngineerModeSession(source)

        assertTrue(session.pressHome())
        assertTrue(source.homePressed)

        source.homePressed = false
        session.close()

        assertFalse(source.homePressed)
        assertFalse(session.open())
        assertFalse(session.pressHome())
        val result = session.run("sh boot")
        assertFalse(result.completed)
        assertNotNull(result.failure)
    }
}
