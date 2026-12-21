package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProvisionedProfileTest {
    @get:Rule
    val files = TemporaryFolder()
    private val staged by lazy { files.newFile("staged.apk").apply { writeText("staged APK contents") } }

    @Test
    fun createsRecordsInstallsAndRegistersThenReusesThePointerWithoutCreationPermission() {
        val android = FakeAndroid()

        assertEquals(InstalledPrimary(10, staged.path), install(android))
        assertEquals(
            listOf("create", "pointer:10", "install:10:true", "register:10", "start:10"),
            android.operations,
        )
        assertEquals("10", android.pointer)
        assertEquals(2, android.pointerReads)
        assertEquals(1, android.policyQueries)
        assertEquals(1, android.preflightChecks)

        android.allowCreation = false
        android.preflightFailure = BootstrapFailure("The device already has a different APK")
        android.operations.clear()
        android.owners[11] = EXPECTED_PROFILE_OWNER
        android.users[11] = ProfileUser(11, enabledWorkProfileOfMain = true, initialized = true)
        assertEquals(10, install(android).userId)
        assertEquals(listOf("install:10:false"), android.operations)
        assertEquals(3, android.pointerReads)
        assertEquals(1, android.policyQueries)
        assertEquals(1, android.preflightChecks)
    }

    @Test
    fun corruptOrMissingTargetsKeepThePointerAndDoNotAdoptAnUnrelatedProfile() {
        val pointers = listOf("", "0", "+10", "010", " 10", "10\n", "\u0661\u0660", "junk", "12", "100000")
        for (pointer in pointers) {
            val android = readyAndroid().apply { this.pointer = pointer }
            refusesInstall(android)
            assertEquals(pointer, android.pointer)
            assertEquals(emptyList<String>(), android.operations)
            assertEquals(0, android.policyQueries)
        }
    }

    @Test
    fun verifiesThePointedProfilesBoundaryOwnerAdminAndAvailabilityBeforeInstalling() {
        listOf<FakeAndroid.() -> Unit>(
            { users[10] = ProfileUser(10, enabledWorkProfileOfMain = false, initialized = true) },
            { owners.remove(10) },
            { owners[10] = "another.admin/another.admin.Receiver" },
            { owners[10] = "app.tekit/app.tekit.OtherAdmin" },
            { adminActive = false },
            { users[10] = ProfileUser(10, enabledWorkProfileOfMain = true, initialized = false) },
            { runningAndUnlocked = false },
        ).forEach { change ->
            val android = readyAndroid().apply(change)
            refusesInstall(android)
            assertEquals(emptyList<String>(), android.operations)
            assertEquals(0, android.policyQueries)
        }
    }

    @Test
    fun rechecksTheExistingProfileWithoutRunningProvisioning() {
        val android = readyAndroid()
        val profiles = ProvisionedProfile(android)
        assertEquals(10, profiles.requireExistingProfile())

        android.runningAndUnlocked = false
        assertThrows(BootstrapFailure::class.java) { profiles.requireExistingProfile() }
        android.pointer = null
        assertThrows(BootstrapFailure::class.java) { profiles.requireExistingProfile() }

        assertEquals(emptyList<String>(), android.operations)
        assertEquals(0, android.policyQueries)
    }

    @Test
    fun requiresTheSavedPointerToStillMatchTheSelectedProfile() {
        val android = readyAndroid()
        val profiles = ProvisionedProfile(android)
        val primary = install(android)
        profiles.requireSelectedProfileReady(primary.userId)

        android.owners[11] = EXPECTED_PROFILE_OWNER
        android.users[11] = ProfileUser(11, enabledWorkProfileOfMain = true, initialized = true)
        for (pointer in listOf("11", "010", null)) {
            android.pointer = pointer
            assertThrows(BootstrapFailure::class.java) { profiles.requireSelectedProfileReady(primary.userId) }
            assertEquals(pointer, android.pointer)
        }
        assertEquals(listOf("install:10:false"), android.operations)
    }

    @Test
    fun rejectsChangedAuthorityOrAvailabilityBeforeReportingReadiness() {
        listOf<FakeAndroid.() -> Unit>(
            { owners.remove(10) },
            { adminActive = false },
            { runningAndUnlocked = false },
        ).forEach { change ->
            val android = readyAndroid()
            val profiles = ProvisionedProfile(android)
            val primary = install(android)

            android.apply(change)

            assertThrows(BootstrapFailure::class.java) { profiles.requireSelectedProfileReady(primary.userId) }
            assertEquals("10", android.pointer)
            assertEquals(listOf("install:10:false"), android.operations)
            assertEquals(0, android.policyQueries)
        }
    }

    @Test
    fun creationPolicyDenialAndInaccessibleServicesDoNotWriteAnything() {
        listOf<FakeAndroid.() -> Unit>(
            { allowCreation = false },
            { policyFailure = SecurityException("permission denied") },
            { pointerFailure = IllegalStateException("settings service unavailable") },
        ).forEach { change ->
            val android = FakeAndroid().apply(change)
            refusesInstall(android)
            assertNull(android.pointer)
            assertEquals(emptyList<String>(), android.operations)
        }
    }

    @Test
    fun incompatibleApkLeavesNoProfileOrPointerAndRetryCanUseMatchingApk() {
        val mismatch = BootstrapFailure("The device already has a different APK")
        val android = FakeAndroid().apply { preflightFailure = mismatch }

        assertEquals(mismatch, assertThrows(BootstrapFailure::class.java) { install(android) })
        assertEquals(emptyList<String>(), android.operations)
        assertNull(android.pointer)

        android.preflightFailure = null
        assertEquals(10, install(android).userId)
        assertEquals("10", android.pointer)
        assertEquals(listOf("create", "pointer:10", "install:10:true", "register:10", "start:10"), android.operations)
        assertEquals(2, android.preflightChecks)
    }

    @Test
    fun packagePreflightFailureStopsBeforeCreatingAProfileOrWritingThePointer() {
        val readFailure = BootstrapFailure("Could not read the device's installed code for app.tekit")
        val android = FakeAndroid().apply { preflightFailure = readFailure }

        assertEquals(readFailure, assertThrows(BootstrapFailure::class.java) { install(android) })
        assertEquals(1, android.preflightChecks)
        assertEquals(emptyList<String>(), android.operations)
        assertNull(android.pointer)
    }

    @Test
    fun platformRefusalToCreateLeavesAnUnpointedProfileAlone() {
        val android = readyAndroid().apply {
            pointer = null
            refuseCreation = true
        }
        refusesInstall(android)
        assertEquals(listOf("create"), android.operations)
        assertNull(android.pointer)
    }

    @Test
    fun validatesTheNewTargetAndPointerReadbackBeforeInstalling() {
        val invalidTarget = FakeAndroid().apply {
            created = ProfileUser(10, enabledWorkProfileOfMain = false, initialized = false)
        }
        refusesInstall(invalidTarget)
        assertEquals(listOf("create"), invalidTarget.operations)
        assertNull(invalidTarget.pointer)

        val failedPointerWrite = FakeAndroid().apply { rejectPointerWrite = true }
        refusesInstall(failedPointerWrite)
        assertEquals(listOf("create", "pointer:10"), failedPointerWrite.operations)
    }

    @Test
    fun failedInstallationKeepsThePointerAndRerunDoesNotRegisterAnExistingUnownedProfile() {
        val android = FakeAndroid().apply { installFailure = BootstrapFailure("Android denied install") }
        refusesInstall(android)
        assertEquals("10", android.pointer)
        assertEquals(listOf("create", "pointer:10", "install:10:true"), android.operations)

        android.operations.clear()
        android.installFailure = null
        refusesInstall(android)
        assertEquals(emptyList<String>(), android.operations)
        assertEquals(1, android.policyQueries)
    }

    @Test
    fun rejectsAnApkMismatchBeforeRegisteringAnOwnerOrReturningTheInstalledProfile() {
        val installed = files.newFile("base.apk").apply { writeText("different APK contents") }
        for (freshProfile in listOf(true, false)) {
            val android = if (freshProfile) FakeAndroid() else readyAndroid()
            val failure = assertThrows(BootstrapFailure::class.java) {
                install(android, installed.path)
            }
            assertTrue(failure.message.orEmpty().contains("does not match the staged APK"))
            val expectedOperations = if (freshProfile) {
                listOf("create", "pointer:10", "install:10:true")
            } else {
                listOf("install:10:false")
            }
            assertEquals(expectedOperations, android.operations)
            assertEquals("10", android.pointer)
        }
    }

    @Test
    fun wakeLockLossAfterCreationReportsTheUnrecordedProfileAndStops() {
        val android = FakeAndroid()
        val lost = BootstrapFailure("WakeLock expired")
        val failure = assertThrows(BootstrapFailure::class.java) {
            ProvisionedProfile(android).installPrimary(
                expectedSha256 = apkSha256(staged),
                requireWakeLock = { if ("create" in android.operations) throw lost },
                preflightNewProfile = android::preflightNewProfile,
            ) { _, _ -> error("Unexpected install") }
        }
        assertEquals("Created work profile user 10 but did not record the pointer: WakeLock expired", failure.message)
        assertEquals(lost, failure.cause)
        assertNull(android.pointer)
        assertEquals(listOf("create"), android.operations)
    }

    @Test
    fun newProfileRequiresOwnerReadbackAndAvailability() {
        val denied = FakeAndroid().apply { ownerRegistrationFailure = SecurityException("registration denied") }
        refusesInstall(denied)
        assertEquals(listOf("create", "pointer:10", "install:10:true", "register:10"), denied.operations)
        assertEquals("10", denied.pointer)

        val wrongOwner = FakeAndroid().apply { registeredOwner = "another.admin/another.admin.Receiver" }
        refusesInstall(wrongOwner)
        assertEquals(listOf("create", "pointer:10", "install:10:true", "register:10"), wrongOwner.operations)
        assertEquals("10", wrongOwner.pointer)

        val locked = FakeAndroid().apply { runningAndUnlocked = false }
        refusesInstall(locked)
        assertEquals("start:10", locked.operations.last())
        assertEquals("10", locked.pointer)
    }

    private fun readyAndroid(): FakeAndroid = FakeAndroid().apply {
        pointer = "10"
        owners[10] = EXPECTED_PROFILE_OWNER
        users[10] = ProfileUser(10, enabledWorkProfileOfMain = true, initialized = true)
    }

    private fun refusesInstall(android: FakeAndroid) {
        assertThrows(BootstrapFailure::class.java) { install(android) }
    }

    private fun install(android: FakeAndroid, sourceDir: String = staged.path): InstalledPrimary =
        ProvisionedProfile(android).installPrimary(
            expectedSha256 = apkSha256(staged),
            requireWakeLock = {},
            preflightNewProfile = android::preflightNewProfile,
        ) { userId, fresh ->
            android.operations += "install:$userId:$fresh"
            android.installFailure?.let { throw it }
            InstalledPrimaryApk(sourceDir, hasSplitApks = false)
        }

    private class FakeAndroid : ProfilePlatform {
        val operations = mutableListOf<String>()
        val users = mutableMapOf<Int, ProfileUser>()
        val owners = mutableMapOf<Int, String>()
        var created = ProfileUser(10, enabledWorkProfileOfMain = true, initialized = false)
        var pointer: String? = null
        var policyQueries = 0
        var pointerReads = 0
        var preflightChecks = 0
        var allowCreation = true
        var refuseCreation = false
        var rejectPointerWrite = false
        var adminActive = true
        var runningAndUnlocked = true
        var registeredOwner = EXPECTED_PROFILE_OWNER
        var policyFailure: Exception? = null
        var pointerFailure: Exception? = null
        var preflightFailure: BootstrapFailure? = null
        var ownerRegistrationFailure: SecurityException? = null
        var installFailure: BootstrapFailure? = null

        fun preflightNewProfile() {
            preflightChecks++
            preflightFailure?.let { throw it }
        }

        override fun readPointer(): String? {
            pointerReads++
            pointerFailure?.let { throw it }
            return pointer
        }

        override fun writePointer(userId: Int) {
            operations += "pointer:$userId"
            if (!rejectPointerWrite) pointer = userId.toString()
        }

        override fun isProvisioningAllowed(): Boolean {
            policyQueries++
            policyFailure?.let { throw it }
            return allowCreation
        }

        override fun createProfile(): Int? {
            operations += "create"
            if (refuseCreation) return null
            users[created.userId] = created
            return created.userId
        }

        override fun userInfo(userId: Int): ProfileUser? = users[userId]

        override fun profileOwner(userId: Int): String? = owners[userId]

        override fun isTekitAdminActive(userId: Int): Boolean = adminActive

        override fun registerProfileOwner(userId: Int) {
            operations += "register:$userId"
            ownerRegistrationFailure?.let { throw it }
            owners[userId] = registeredOwner
        }

        override fun isRunningAndUnlocked(userId: Int): Boolean = runningAndUnlocked

        override fun startAndAwaitReady(userId: Int): Boolean {
            operations += "start:$userId"
            if (!runningAndUnlocked) return false
            users[userId] = users.getValue(userId).copy(initialized = true)
            return true
        }
    }
}
