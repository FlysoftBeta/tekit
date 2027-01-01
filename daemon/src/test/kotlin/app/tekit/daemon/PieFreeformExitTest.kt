package app.tekit.daemon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PieFreeformExitTest {
    // Display 0, stack 9, task 25 with default bounds and task 26 with an override.
    private val dump = byteArrayOf(
        0x12, 16,                   // WindowManagerServiceDumpProto.root_window_container
        0x12, 14,                   // RootWindowContainerProto.displays
        0x1a, 12, 0x10, 9,         // DisplayProto.stacks and StackProto.id
        0x1a, 4, 0x10, 25, 0x20, 1, // StackProto.tasks, TaskProto.id and TaskProto.fills_parent
        0x1a, 2, 0x10, 26,         // ProtoOutputStream omits fills_parent when false
    )

    @Test
    fun verifiesOnlyTheSelectedTasksBounds() {
        assertTrue(PieFreeformExit.readFillsParent(dump, 0, 9, 25))
        assertFalse(PieFreeformExit.readFillsParent(dump, 0, 9, 26))
    }

    @Test
    fun readsTheStacksBoundsIndependentlyOfItsTasks() {
        assertFalse(PieFreeformExit.readStackFillsParent(dump, 0, 9))
        val inheritedStack = byteArrayOf(0x12, 18, 0x12, 16, 0x1a, 14, 0x20, 1) + dump.copyOfRange(6, dump.size)
        assertTrue(PieFreeformExit.readStackFillsParent(inheritedStack, 0, 9))
        assertFalse(PieFreeformExit.readFillsParent(inheritedStack, 0, 9, 26))
    }

    @Test
    fun rejectsWrongStackAndIncompleteDump() {
        assertThrows(NoSuchElementException::class.java) {
            PieFreeformExit.readFillsParent(dump, 0, 8, 25)
        }
        assertThrows(IllegalStateException::class.java) {
            PieFreeformExit.readFillsParent(dump.copyOf(dump.size - 1), 0, 9, 25)
        }
    }

    @Test
    fun treatsOnlyAZeroRotationPauseCountAsIdle() {
        assertTrue(PieFreeformExit.readNativeDragIdle("  mDeferredRotationPauseCount=0\n"))
        assertFalse(PieFreeformExit.readNativeDragIdle("  mDeferredRotationPauseCount=1\n"))
        assertFalse(PieFreeformExit.readNativeDragIdle("  mDeferredRotationPauseCount=2\r\n"))
    }

    @Test
    fun rejectsMissingOrAmbiguousNativeDragState() {
        assertThrows(IllegalStateException::class.java) {
            PieFreeformExit.readNativeDragIdle("WINDOW MANAGER WINDOWS\n")
        }
        assertThrows(IllegalStateException::class.java) {
            PieFreeformExit.readNativeDragIdle("  mDeferredRotationPauseCount=0\n  mDeferredRotationPauseCount=1\n")
        }
    }
}
