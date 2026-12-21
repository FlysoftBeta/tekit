package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagementChangesTest {
    @Test
    fun `a failed owner registration aborts observer startup`() {
        val registrationFailure = SecurityException("owner registration denied")
        val reportedFailures = mutableListOf<RuntimeException>()
        val observer = ManagementChanges(
            registerOwner = { throw registrationFailure },
            registerProfilePointer = { throw AssertionError("Owner registration failed") },
            reportFailure = { _, failure -> reportedFailures.add(failure) },
        )

        assertFalse(observer.start { throw AssertionError("Observer startup failed") })
        assertEquals(listOf(registrationFailure), reportedFailures)
    }

    @Test
    fun `failed pointer registration releases the owner receiver and disables late callbacks`() {
        val registrationFailure = SecurityException("pointer registration denied")
        val reportedFailures = mutableListOf<RuntimeException>()
        var ownerUnregistrations = 0
        lateinit var ownerChanged: () -> Unit
        val observer = ManagementChanges(
            registerOwner = register@ { notifyChanged ->
                ownerChanged = notifyChanged
                return@register { ownerUnregistrations++ }
            },
            registerProfilePointer = { throw registrationFailure },
            reportFailure = { _, failure -> reportedFailures.add(failure) },
        )

        assertFalse(observer.start { throw AssertionError("Observer startup failed") })
        assertEquals(1, ownerUnregistrations)
        assertEquals(listOf(registrationFailure), reportedFailures)
        ownerChanged()
    }

    @Test
    fun `failed receiver cleanup cannot obscure startup failure or reactivate the callback`() {
        val registrationFailure = SecurityException("pointer registration denied")
        val cleanupFailure = IllegalArgumentException("owner unregistration failed")
        val reportedFailures = mutableListOf<RuntimeException>()
        lateinit var ownerChanged: () -> Unit
        val observer = ManagementChanges(
            registerOwner = register@ { notifyChanged ->
                ownerChanged = notifyChanged
                return@register { throw cleanupFailure }
            },
            registerProfilePointer = { throw registrationFailure },
            reportFailure = { _, failure -> reportedFailures.add(failure) },
        )

        assertFalse(observer.start { throw AssertionError("Observer startup failed") })
        assertEquals(listOf(cleanupFailure, registrationFailure), reportedFailures)
        ownerChanged()
    }

    @Test
    fun `a failed callback cannot prevent other windows from checking their authority`() {
        lateinit var changed: () -> Unit
        val failure = IllegalStateException("Window already detached")
        val errors = mutableListOf<RuntimeException>()
        val observer = ManagementChanges(
            registerOwner = register@ { callback ->
                changed = callback
                return@register {}
            },
            registerProfilePointer = {},
            reportFailure = { _, error -> errors.add(error) },
        )
        var rechecked = false
        assertTrue(observer.start {})
        observer.observe { throw failure }
        observer.observe { rechecked = true }

        changed()

        assertTrue(rechecked)
        assertEquals(listOf(failure), errors)
    }

    @Test
    fun `owner and pointer hints reach the process and every active window with one platform registration`() {
        var ownerRegistrations = 0
        var pointerRegistrations = 0
        lateinit var ownerChanged: () -> Unit
        lateinit var pointerChanged: () -> Unit
        val observer = ManagementChanges(
            registerOwner = register@ { notifyChanged ->
                ownerRegistrations++
                ownerChanged = notifyChanged
                return@register { throw AssertionError("Owner observer lives with the application") }
            },
            registerProfilePointer = { notifyChanged ->
                pointerRegistrations++
                pointerChanged = notifyChanged
            },
            reportFailure = { _, failure -> throw AssertionError("Could not start observer", failure) },
        )
        val notified = mutableListOf<String>()
        assertTrue(observer.start { notified.add("application") })
        lateinit var stopActivity: () -> Unit
        stopActivity = observer.observe {
            notified.add("activity")
            stopActivity()
        }
        val stopOverlay = observer.observe { notified.add("overlay") }

        ownerChanged()
        assertEquals(listOf("application", "activity", "overlay"), notified)
        notified.clear()

        pointerChanged()
        assertEquals(listOf("application", "overlay"), notified)
        notified.clear()

        stopOverlay()
        stopOverlay()
        ownerChanged()
        assertEquals(listOf("application"), notified)
        assertEquals(1, ownerRegistrations)
        assertEquals(1, pointerRegistrations)
    }
}
