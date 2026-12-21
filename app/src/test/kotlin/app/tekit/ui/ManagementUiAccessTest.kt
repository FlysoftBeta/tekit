package app.tekit.ui

import app.tekit.ManagementAuthority
import app.tekit.RoleResolver
import app.tekit.RuntimeRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ManagementUiAccessTest {
    @Test
    fun `authorized processes can open matching and shared entries`() {
        for (role in listOf(RuntimeRole.PRIMARY, RuntimeRole.COMPANION)) {
            assertEquals(ManagementUiAccess.ALLOWED, managementUiAccess(role, role) { role })
            assertEquals(ManagementUiAccess.ALLOWED, managementUiAccess(null, role) { role })
        }
    }

    @Test
    fun `authorized processes close entries reserved for the other role`() {
        assertEquals(
            ManagementUiAccess.CLOSE,
            managementUiAccess(RuntimeRole.PRIMARY, RuntimeRole.COMPANION) { RuntimeRole.COMPANION },
        )
        assertEquals(
            ManagementUiAccess.CLOSE,
            managementUiAccess(RuntimeRole.COMPANION, RuntimeRole.PRIMARY) { RuntimeRole.PRIMARY },
        )
    }

    @Test
    fun `Primary rechecks the configured profile and local management authority`() {
        val userId = 10
        var managedProfileUser: Int? = userId
        var authorized = true
        fun access(processRole: RuntimeRole = RuntimeRole.PRIMARY) = managementUiAccess(RuntimeRole.PRIMARY, processRole) {
            RoleResolver.resolve(
                userId,
                primaryAllowed = { ManagementAuthority.primaryAllowed(userId, { managedProfileUser }, { authorized }) },
                companionAllowed = { false },
            )
        }

        assertEquals(ManagementUiAccess.ALLOWED, access())
        managedProfileUser = 11
        assertEquals(ManagementUiAccess.REINSTALL, access())
        managedProfileUser = null
        assertEquals(ManagementUiAccess.REINSTALL, access())
        managedProfileUser = userId
        assertEquals(ManagementUiAccess.ALLOWED, access())
        assertEquals(ManagementUiAccess.REINSTALL, access(RuntimeRole.UNSUPPORTED))
        authorized = false
        assertEquals(ManagementUiAccess.REINSTALL, access())
    }

    @Test
    fun `Companion rechecks local management authority`() {
        var authorized = true
        fun access() = managementUiAccess(RuntimeRole.COMPANION, RuntimeRole.COMPANION) {
            RoleResolver.resolve(
                0,
                primaryAllowed = { false },
                companionAllowed = { ManagementAuthority.companionAllowed(0) { authorized } },
            )
        }

        assertEquals(ManagementUiAccess.ALLOWED, access())
        authorized = false
        assertEquals(ManagementUiAccess.REINSTALL, access())
    }

    @Test
    fun `a process started without authority requires reinstall even after authority is granted`() {
        var liveRole = RuntimeRole.UNSUPPORTED
        fun access() = managementUiAccess(null, RuntimeRole.UNSUPPORTED) { liveRole }

        assertEquals(ManagementUiAccess.REINSTALL, access())
        liveRole = RuntimeRole.COMPANION
        assertEquals(ManagementUiAccess.REINSTALL, access())
    }

    @Test
    fun `failed authority query requires reinstall even for an entry reserved for the other role`() {
        val access = managementUiAccess(RuntimeRole.PRIMARY, RuntimeRole.COMPANION) {
            throw SecurityException("owner query denied")
        }
        assertEquals(ManagementUiAccess.REINSTALL, access)
    }

    @Test
    fun `a failed owner registration aborts observer startup`() {
        val registrationFailure = SecurityException("owner registration denied")
        val failure = runCatching {
            observeManagementUiAccess(
                onChanged = { error("Observer startup failed") },
                registerOwner = { throw registrationFailure },
                registerPointer = { error("Owner registration failed") },
                onCleanupFailure = { throw it },
            )
        }.exceptionOrNull()

        assertSame(registrationFailure, failure)
    }

    @Test
    fun `a failed pointer registration releases the owner observer and rejects late callbacks`() {
        val registrationFailure = SecurityException("pointer registration denied")
        val cleanupFailure = IllegalArgumentException("owner unregistration failed")
        val cleanupFailures = mutableListOf<RuntimeException>()
        lateinit var ownerChanged: () -> Unit
        val failure = runCatching {
            observeManagementUiAccess(
                onChanged = { error("Observer startup failed") },
                registerOwner = register@ { notifyChanged ->
                    ownerChanged = notifyChanged
                    return@register { throw cleanupFailure }
                },
                registerPointer = { throw registrationFailure },
                onCleanupFailure = { cleanupFailures.add(it) },
            )
        }.exceptionOrNull()

        assertSame(registrationFailure, failure)
        assertEquals(listOf(cleanupFailure), cleanupFailures)
        ownerChanged()
    }

    @Test
    fun `stopping observers disables callbacks and attempts both cleanups`() {
        val cleanupFailure = IllegalArgumentException("pointer unregistration failed")
        val cleanupFailures = mutableListOf<RuntimeException>()
        var changes = 0
        var ownerUnregistrations = 0
        lateinit var ownerChanged: () -> Unit
        lateinit var pointerChanged: () -> Unit
        val stop = observeManagementUiAccess(
            onChanged = { changes++ },
            registerOwner = register@ { notifyChanged ->
                ownerChanged = notifyChanged
                return@register { ownerUnregistrations++ }
            },
            registerPointer = register@ { notifyChanged ->
                pointerChanged = notifyChanged
                return@register { throw cleanupFailure }
            },
            onCleanupFailure = { cleanupFailures.add(it) },
        )

        ownerChanged()
        pointerChanged()
        assertEquals(2, changes)

        stop()
        stop()
        ownerChanged()
        pointerChanged()
        assertEquals(2, changes)
        assertEquals(1, ownerUnregistrations)
        assertEquals(listOf(cleanupFailure), cleanupFailures)
    }
}
