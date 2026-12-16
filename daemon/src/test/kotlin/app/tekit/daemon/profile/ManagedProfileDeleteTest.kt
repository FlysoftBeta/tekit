package app.tekit.daemon.profile

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedProfileDeleteTest {
    private val mainUser = ProfileUser(
        userId = 0,
        managed = false,
        enabled = true,
        quietMode = false,
        initialized = true,
    )

    private fun managed(id: Int = 10) = ProfileUser(
        userId = id,
        managed = true,
        enabled = true,
        quietMode = false,
        initialized = true,
    )

    private class FakeDevices(
        var users: List<ProfileUser>,
        var supports: Boolean = true,
        var deleteResult: Boolean = true,
    ) : ManagedProfileDeleteDevices {
        var deleteCalls = 0
        var supportsCalls = 0
        var profilesThrows: Exception? = null
        var supportsThrows: Exception? = null
        var deleteThrows: Exception? = null
        var onDelete: (() -> Unit)? = null

        override fun profiles(parentUserId: Int): List<ProfileUser> {
            profilesThrows?.let { throw it }
            return users
        }

        override fun supportsDelete(): Boolean {
            supportsCalls++
            supportsThrows?.let { throw it }
            return supports
        }

        override fun deleteProfile(userId: Int): Boolean {
            deleteCalls++
            onDelete?.invoke()
            deleteThrows?.let { throw it }
            if (deleteResult) {
                users = users.filterNot { it.userId == userId }
            }
            return deleteResult
        }
    }

    private class Harness(
        users: List<ProfileUser>,
        marker: String? = "10",
        targetUserId: Int = 10,
        supports: Boolean = true,
        deleteResult: Boolean = true,
    ) {
        val devices = FakeDevices(users, supports, deleteResult)
        var markerValue: String? = marker
        val markerWrites = mutableListOf<String?>()
        var markerReadThrows: Exception? = null
        var markerWriteThrows: Exception? = null
        var autoActivationValue: String? = "1"
        val autoActivationWrites = mutableListOf<String?>()
        var autoActivationReadThrows: Exception? = null
        var autoActivationWriteThrows: Exception? = null
        var ensureStops = 0
        var stopHook: () -> Unit = {}
        val scheduled = mutableListOf<() -> Unit>()
        var shutdowns = 0
        var waitCalls = 0
        var waitHook: () -> Unit = {}
        val errors = mutableListOf<String>()
        val logs = mutableListOf<String>()

        val operation = ManagedProfileDelete(
            targetUserId = targetUserId,
            devices = devices,
            readMarker = {
                markerReadThrows?.let { throw it }
                markerValue
            },
            writeMarker = { value ->
                markerWriteThrows?.let { throw it }
                markerValue = value
                markerWrites += value
            },
            readAutoActivation = {
                autoActivationReadThrows?.let { throw it }
                autoActivationValue
            },
            writeAutoActivation = { value ->
                autoActivationWriteThrows?.let { throw it }
                autoActivationValue = value
                autoActivationWrites += value
            },
            stopMainEnsure = {
                ensureStops++
                stopHook()
            },
            scheduleAfterReply = { task -> scheduled += task },
            shutdown = { shutdowns++ },
            recordError = { message -> errors += message },
            log = { message -> logs += message },
            waitForDeletion = {
                waitCalls++
                waitHook()
            },
        )

        fun runScheduled() {
            val tasks = scheduled.toList()
            scheduled.clear()
            tasks.forEach { it() }
        }
    }

    @Test
    fun deletesTheManagedProfileAfterTheReplyAndClearsItsMarker() {
        val harness = Harness(listOf(mainUser, managed()))

        val result = harness.operation.run()

        assertTrue(result.failures.isEmpty())
        assertEquals(0, harness.devices.deleteCalls)
        assertEquals(1, harness.scheduled.size)
        assertTrue(harness.markerWrites.isEmpty())
        assertEquals(0, harness.shutdowns)

        harness.runScheduled()

        assertEquals(1, harness.devices.deleteCalls)
        assertEquals(listOf<String?>(null), harness.markerWrites)
        assertEquals(1, harness.shutdowns)
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun aDeletedManagedProfileKeepsAnotherProfilesMarker() {
        val harness = Harness(listOf(mainUser, managed()), marker = "11")

        harness.operation.run()
        harness.runScheduled()

        assertEquals(1, harness.devices.deleteCalls)
        assertEquals("11", harness.markerValue)
        assertTrue(harness.markerWrites.isEmpty())
        assertEquals(1, harness.shutdowns)
    }

    @Test
    fun anAlreadyAbsentProfileIsIdempotentAndClearsItsOwnMarker() {
        val harness = Harness(listOf(mainUser), marker = "10")

        val result = harness.operation.run()

        assertTrue(result.failures.isEmpty())
        assertEquals(0, harness.devices.deleteCalls)
        assertEquals(listOf<String?>(null), harness.markerWrites)
        assertEquals(1, harness.scheduled.size)
        assertEquals(0, harness.shutdowns)

        harness.runScheduled()

        assertEquals(0, harness.devices.deleteCalls)
        assertEquals(1, harness.shutdowns)
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun anAlreadyAbsentProfileKeepsAnotherProfilesMarker() {
        val harness = Harness(listOf(mainUser), marker = "11")

        val result = harness.operation.run()

        assertTrue(result.failures.isEmpty())
        assertTrue(harness.markerWrites.isEmpty())
        harness.runScheduled()
        assertEquals("11", harness.markerValue)
        assertEquals(1, harness.shutdowns)
    }

    @Test
    fun anAlreadyAbsentProfileWithoutAMarkerWritesNothing() {
        val harness = Harness(listOf(mainUser), marker = null)
        harness.autoActivationValue = null

        val result = harness.operation.run()
        harness.runScheduled()

        assertTrue(result.failures.isEmpty())
        assertTrue(harness.markerWrites.isEmpty())
        assertTrue(harness.autoActivationWrites.isEmpty())
        assertEquals(1, harness.shutdowns)
    }

    @Test
    fun aMarkerWriteFailureForAnAlreadyAbsentProfileIsReturned() {
        val harness = Harness(listOf(mainUser), marker = "10")
        harness.markerWriteThrows = RpcException(ErrorCode.PERMISSION_DENIED, "refused")

        val result = harness.operation.run()

        val failure = result.failures.single()
        assertEquals(ErrorCode.PERMISSION_DENIED, failure.error.code)
        assertTrue(
            failure.error.message.contains("clear tekit_managed_profile_user: refused"),
        )
        harness.runScheduled()
        assertEquals(1, harness.shutdowns)
    }

    @Test
    fun theMainUserTargetIsRefusedWithoutTouchingAnything() {
        val harness = Harness(listOf(mainUser, managed()), targetUserId = 0)

        val result = harness.operation.run()

        assertEquals(ErrorCode.BAD_REQUEST, result.failures.single().error.code)
        assertEquals(0, harness.devices.deleteCalls)
        assertTrue(harness.scheduled.isEmpty())
        assertTrue(harness.markerWrites.isEmpty())
        assertEquals(0, harness.shutdowns)
    }

    @Test
    fun aNonManagedTargetIsRefusedWithoutTouchingAnything() {
        val secondary = ProfileUser(
            userId = 11,
            managed = false,
            enabled = true,
            quietMode = false,
            initialized = true,
        )
        val harness = Harness(listOf(mainUser, secondary), marker = "11", targetUserId = 11)

        val result = harness.operation.run()

        assertEquals(ErrorCode.BAD_REQUEST, result.failures.single().error.code)
        assertEquals(0, harness.devices.deleteCalls)
        assertTrue(harness.scheduled.isEmpty())
        assertTrue(harness.markerWrites.isEmpty())
        assertEquals(0, harness.shutdowns)
    }

    @Test
    fun aProfileListFailureIsReturnedBeforeScheduling() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.devices.profilesThrows = RpcException(ErrorCode.UNAVAILABLE, "the user service is gone")

        val result = harness.operation.run()

        val failure = result.failures.single()
        assertEquals(ErrorCode.UNAVAILABLE, failure.error.code)
        assertTrue(
            failure.error.message.contains(
                "read the profiles of user 0: the user service is gone",
            ),
        )
        assertTrue(harness.scheduled.isEmpty())
        assertTrue(harness.markerWrites.isEmpty())
        assertEquals(0, harness.devices.deleteCalls)
    }

    @Test
    fun aMarkerReadFailureIsReturnedBeforeScheduling() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.markerReadThrows = IllegalStateException("the settings provider is unavailable")

        val result = harness.operation.run()

        val failure = result.failures.single()
        assertEquals(ErrorCode.INTERNAL, failure.error.code)
        assertTrue(failure.error.message.contains("read tekit_managed_profile_user"))
        assertTrue(harness.scheduled.isEmpty())
        assertEquals(0, harness.devices.deleteCalls)
    }

    @Test
    fun aMissingDeletionMethodIsReturnedBeforeScheduling() {
        val harness = Harness(listOf(mainUser, managed()), supports = false)

        val result = harness.operation.run()

        assertEquals(ErrorCode.UNAVAILABLE, result.failures.single().error.code)
        assertTrue(harness.scheduled.isEmpty())
        assertEquals(0, harness.devices.deleteCalls)
        assertEquals(0, harness.shutdowns)
    }

    @Test
    fun aDeletionThatLeavesTheProfileRecordsTheFailureAfterTheConfirmWindow() {
        val harness = Harness(listOf(mainUser, managed()), deleteResult = false)

        val result = harness.operation.run()
        assertTrue(result.failures.isEmpty())
        harness.runScheduled()

        assertEquals(1, harness.devices.deleteCalls)
        assertEquals(PROFILE_DELETE_CONFIRM_CHECKS, harness.waitCalls)
        assertEquals(1, harness.errors.size)
        assertTrue(harness.errors.single().contains("still present"))
        assertEquals(0, harness.shutdowns)
        assertTrue(harness.markerWrites.isEmpty())
        assertEquals("10", harness.markerValue)
    }

    @Test
    fun aProfileThatDisappearsAfterItsFirstRecheckIsConfirmed() {
        val harness = Harness(listOf(mainUser, managed()), deleteResult = false)
        harness.waitHook = {
            harness.devices.users = harness.devices.users.filterNot { it.userId == 10 }
        }

        val result = harness.operation.run()
        assertTrue(result.failures.isEmpty())
        harness.runScheduled()

        assertEquals(1, harness.devices.deleteCalls)
        assertEquals(1, harness.waitCalls)
        assertEquals(listOf<String?>(null), harness.markerWrites)
        assertEquals(1, harness.shutdowns)
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun aDeletionExceptionThatLeavesTheProfileRecordsTheFailureAndKeepsServing() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.devices.deleteThrows = RpcException(ErrorCode.PERMISSION_DENIED, "refused")

        harness.operation.run()
        harness.runScheduled()

        assertEquals(1, harness.devices.deleteCalls)
        assertEquals(PROFILE_DELETE_CONFIRM_CHECKS, harness.waitCalls)
        assertEquals(1, harness.errors.size)
        assertTrue(harness.errors.single().contains("refused"))
        assertEquals(0, harness.shutdowns)
        assertTrue(harness.markerWrites.isEmpty())
    }

    @Test
    fun aDeletionFailureAfterTheProfileDisappearsStillClearsTheMarkerAndExits() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.devices.onDelete = {
            harness.devices.users = harness.devices.users.filterNot { it.userId == 10 }
        }
        harness.devices.deleteThrows = RpcException(ErrorCode.PERMISSION_DENIED, "refused")

        harness.operation.run()
        harness.runScheduled()

        assertEquals(listOf<String?>(null), harness.markerWrites)
        assertEquals(1, harness.shutdowns)
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun aMarkerCleanupFailureAfterDeletionIsRecordedAndTheDaemonStillExits() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.markerWriteThrows = IllegalStateException("the settings provider is gone")

        harness.operation.run()
        harness.runScheduled()

        assertEquals(1, harness.shutdowns)
        assertEquals(1, harness.errors.size)
        assertTrue(harness.errors.single().contains("was not cleared"))
    }

    @Test
    fun aSupportsDeleteFailureIsReturnedBeforeScheduling() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.devices.supportsThrows = IllegalStateException("the user manager is unavailable")

        val result = harness.operation.run()

        assertEquals(ErrorCode.INTERNAL, result.failures.single().error.code)
        assertTrue(harness.scheduled.isEmpty())
        assertEquals(0, harness.devices.deleteCalls)
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun deletingTheManagedProfileClearsTheMainUserAutoActivationMirror() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.stopHook = { assertTrue(harness.autoActivationWrites.isEmpty()) }

        val result = harness.operation.run()
        assertTrue(harness.autoActivationWrites.isEmpty())

        harness.runScheduled()

        assertTrue(result.failures.isEmpty())
        assertEquals(listOf<String?>(null), harness.autoActivationWrites)
        assertEquals(null, harness.autoActivationValue)
        assertEquals(1, harness.ensureStops)
        assertEquals(1, harness.shutdowns)
    }

    @Test
    fun anAlreadyAbsentProfileClearsTheMainUserAutoActivationMirrorBeforeTheReply() {
        val harness = Harness(listOf(mainUser), marker = "10")
        harness.stopHook = { assertTrue(harness.autoActivationWrites.isEmpty()) }

        val result = harness.operation.run()

        assertTrue(result.failures.isEmpty())
        assertEquals(listOf<String?>(null), harness.autoActivationWrites)
        assertEquals(null, harness.autoActivationValue)
        assertEquals(1, harness.ensureStops)
        assertEquals(1, harness.scheduled.size)
    }

    @Test
    fun anAbsentAutoActivationMirrorNeedsNoWrite() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.autoActivationValue = null

        harness.operation.run()
        harness.runScheduled()

        assertTrue(harness.autoActivationWrites.isEmpty())
        assertEquals(1, harness.shutdowns)
    }

    @Test
    fun aFailedDeletionKeepsTheMainUserAutoActivationMirror() {
        val harness = Harness(listOf(mainUser, managed()), deleteResult = false)

        harness.operation.run()
        harness.runScheduled()

        assertTrue(harness.autoActivationWrites.isEmpty())
        assertEquals("1", harness.autoActivationValue)
        assertEquals(0, harness.ensureStops)
        assertEquals(0, harness.shutdowns)
    }

    @Test
    fun anAutoActivationCleanupFailureForAnAlreadyAbsentProfileIsReturned() {
        val harness = Harness(listOf(mainUser), marker = "10")
        harness.autoActivationWriteThrows = RpcException(ErrorCode.PERMISSION_DENIED, "refused")

        val result = harness.operation.run()

        val failure = result.failures.single()
        assertEquals(ErrorCode.PERMISSION_DENIED, failure.error.code)
        assertTrue(
            failure.error.message.contains("clear tekit_auto_activation_enabled: refused"),
        )
        harness.runScheduled()
        assertEquals(1, harness.shutdowns)
    }

    @Test
    fun anAutoActivationCleanupFailureAfterDeletionIsRecordedAndTheDaemonStillExits() {
        val harness = Harness(listOf(mainUser, managed()))
        harness.autoActivationWriteThrows = IllegalStateException("the settings provider is gone")

        harness.operation.run()
        harness.runScheduled()

        assertEquals(1, harness.shutdowns)
        assertEquals(1, harness.errors.size)
        assertTrue(harness.errors.single().contains("tekit_auto_activation_enabled was not cleared"))
    }

    @Test
    fun anAutoActivationReadFailureForAnAlreadyAbsentProfileIsReturned() {
        val harness = Harness(listOf(mainUser), marker = "10")
        harness.autoActivationReadThrows = IllegalStateException("the settings provider is gone")

        val result = harness.operation.run()

        val failure = result.failures.single()
        assertEquals(ErrorCode.INTERNAL, failure.error.code)
        assertTrue(failure.error.message.contains("clear tekit_auto_activation_enabled"))
        harness.runScheduled()
        assertEquals(1, harness.shutdowns)
    }
}
