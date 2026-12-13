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
     * [running] keeps `start_btn1` on `END` the way the observed page does; only `CLEAR DATA`
     * resets it when [clearResets] is true.
     */
    private class FakeSource : WindowSource {
        var page = Page.TABS
        var reportIds = true
        var running = false
        var clearPresent = true
        var clearUsesDescription = false
        var clearResets = true
        var acceptText = true
        var homeResult = true
        var homePressed = false
        var fieldText: String? = null
        val events = mutableListOf<String>()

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
            val root = FakeNode()
            root.add(
                FakeNode(
                    className = "android.widget.EditText",
                    editable = true,
                    viewId = id("adb_shell_cmd1"),
                    onSetText = { node, value ->
                        events += "text"
                        if (!acceptText) {
                            false
                        } else {
                            fieldText = value
                            node.text = value
                            true
                        }
                    },
                ),
            )
            root.add(
                FakeNode(
                    text = if (running) "END" else "START",
                    viewId = id("start_btn1"),
                    clickable = true,
                    onClick = {
                        events += if (running) "end" else "start"
                        running = true
                    },
                ),
            )
            if (clearPresent) {
                root.add(
                    FakeNode(
                        text = if (clearUsesDescription) null else "CLEAR DATA",
                        contentDescription = if (clearUsesDescription) "CLEAR DATA" else null,
                        clickable = true,
                        onClick = {
                            events += "clear"
                            if (clearResets) running = false
                        },
                    ),
                )
            }
            root.add(FakeNode(text = "Command result:"))
            return root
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
    fun submitsTheShortScriptCommandAndReturnsThePageText() {
        val source = FakeSource().apply { page = Page.COMMAND }
        val session = EngineerModeSession(source)

        val result = session.submit("/system/bin/sh /sdcard/tekit/row.sh")

        assertTrue(result.submitted)
        assertNull(result.failure)
        assertEquals("/system/bin/sh /sdcard/tekit/row.sh", result.command)
        assertEquals("/system/bin/sh /sdcard/tekit/row.sh", source.fieldText)
        assertEquals(listOf("text", "start"), source.events)
        assertTrue(result.pageText.contains("Command result:"))
        assertFalse(source.homePressed)
    }

    @Test
    fun resetsAnEndPageWithClearDataBeforeSubmitting() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            running = true
        }
        val session = EngineerModeSession(source)

        val result = session.submit("/system/bin/sh /sdcard/tekit/row.sh")

        assertTrue(result.submitted)
        assertEquals("/system/bin/sh /sdcard/tekit/row.sh", source.fieldText)
        assertEquals(listOf("clear", "text", "start"), source.events)
    }

    @Test
    fun findsClearDataByContentDescription() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            running = true
            clearUsesDescription = true
        }
        val session = EngineerModeSession(source)

        assertTrue(session.submit("/system/bin/sh /sdcard/tekit/row.sh").submitted)
        assertEquals(listOf("clear", "text", "start"), source.events)
    }

    @Test
    fun failsWhenClearDataDoesNotReturnTheButtonToStart() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            running = true
            clearResets = false
        }
        val session = EngineerModeSession(source)

        val result = session.submit("/system/bin/sh /sdcard/tekit/row.sh")

        assertFalse(result.submitted)
        assertNotNull(result.failure)
        assertTrue(result.failure.orEmpty().contains("CLEAR DATA"))
        assertEquals(listOf("clear"), source.events)
        assertNull(source.fieldText)
    }

    @Test
    fun failsWhenTheEndPageHasNoClearDataButton() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            running = true
            clearPresent = false
        }
        val session = EngineerModeSession(source)

        val result = session.submit("/system/bin/sh /sdcard/tekit/row.sh")

        assertFalse(result.submitted)
        assertNotNull(result.failure)
        assertTrue(result.failure.orEmpty().contains("CLEAR DATA"))
        assertTrue(source.events.isEmpty())
    }

    @Test
    fun failsWhenTheCommandTextCannotBeEntered() {
        val source = FakeSource().apply {
            page = Page.COMMAND
            acceptText = false
        }
        val session = EngineerModeSession(source)

        val result = session.submit("/system/bin/sh /sdcard/tekit/row.sh")

        assertFalse(result.submitted)
        assertTrue(result.failure.orEmpty().contains("text could not be entered"))
        assertFalse(source.events.contains("start"))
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
    fun failsTheSubmissionOnTheWrongPage() {
        val source = FakeSource().apply { page = Page.HOME }
        val session = EngineerModeSession(source)

        val result = session.submit("/system/bin/sh /sdcard/tekit/row.sh")

        assertFalse(result.submitted)
        assertNotNull(result.failure)
        assertEquals("Home", result.pageText)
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
        val result = session.submit("/system/bin/sh /sdcard/tekit/row.sh")
        assertFalse(result.submitted)
        assertNotNull(result.failure)
    }
}
