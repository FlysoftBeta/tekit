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
        assertEquals(1, android.preflightChecks)

        android.refuseCreation = true
        android.preflightFailure = BootstrapFailure("The device already has a different APK")
        android.operations.clear()
        android.owners[11] = EXPECTED_PROFILE_OWNER
        android.users[11] = android.users.getValue(10).copy(userId = 11)
        assertEquals(10, install(android).userId)
        assertEquals(listOf("install:10:false"), android.operations)
        assertEquals(1, android.preflightChecks)
    }

    @Test
    fun malformedPointersKeepThePointerAndDoNotStartProvisioning() {
        val pointers = listOf("", "0", "+10", "010", " 10", "10\n", "\u0661\u0660", "junk", "100000")
        for (pointer in pointers) {
            val android = pointedAndroid().apply { this.pointer = pointer }
            refusesInstall(android)
            assertEquals(pointer, android.pointer)
            assertEquals(emptyList<String>(), android.operations)
        }
    }

    @Test
    fun redeploysAfterThePointedProfileIsGoneWithoutAdoptingAnotherProfile() {
        val android = FakeAndroid().apply {
            pointer = "12"
            users[11] = created.copy(userId = 11, initialized = true)
            owners[11] = EXPECTED_PROFILE_OWNER
        }
        assertThrows(BootstrapFailure::class.java) { ProvisionedProfile(android).requireExistingProfile() }
        assertEquals("12", android.pointer)
        assertEquals(emptyList<String>(), android.operations)

        assertEquals(InstalledPrimary(10, staged.path), install(android))
        assertEquals("10", android.pointer)
        assertEquals(listOf("create", "pointer:10", "install:10:true", "register:10", "start:10"), android.operations)
        assertEquals(1, android.preflightChecks)
    }

    @Test
    fun publishesTheNewProfileWhenDeletionClearsTheAbsentUsersPointer() {
        val clearPointer: FakeAndroid.() -> Unit = { pointer = null }
        for (clearAfterCreate in listOf(false, true)) {
            val android = FakeAndroid().apply {
                pointer = "12"
                if (clearAfterCreate) afterCreate = clearPointer else afterPreflight = clearPointer
            }

            assertEquals(InstalledPrimary(10, staged.path), install(android))
            assertEquals("10", android.pointer)
            assertEquals(listOf("create", "pointer:10", "install:10:true", "register:10", "start:10"), android.operations)
        }
    }

    @Test
    fun stalePointerRecoveryRequiresSuccessfulUserReadsAndPackagePreflight() {
        val android = FakeAndroid().apply { pointer = "12" }
        android.userInfoFailure = SecurityException("user service denied access")
        refusesInstall(android)
        assertEquals(0, android.preflightChecks)

        android.userInfoFailure = null
        android.preflightFailure = BootstrapFailure("The device already has a different APK")
        refusesInstall(android)
        assertEquals(1, android.preflightChecks)

        android.preflightFailure = null
        android.afterPreflight = { userInfoFailure = SecurityException("user service denied access") }
        refusesInstall(android)
        assertEquals(2, android.preflightChecks)
        assertEquals("12", android.pointer)
        assertEquals(emptyList<String>(), android.operations)
    }

    @Test
    fun stopsBeforeCreatingIfPreflightChangesThePointerOrThePointedUserBecomesVisible() {
        for (initialPointer in listOf(null, "12")) {
            val android = FakeAndroid().apply {
                pointer = initialPointer
                afterPreflight = { pointer = "11" }
            }
            refusesInstall(android)
            assertEquals("11", android.pointer)
            assertEquals(emptyList<String>(), android.operations)
        }

        val visible = FakeAndroid().apply {
            pointer = "12"
            afterPreflight = { users[12] = created.copy(userId = 12, enabledWorkProfileOfMain = false) }
        }
        refusesInstall(visible)
        assertEquals("12", visible.pointer)
        assertEquals(emptyList<String>(), visible.operations)
    }

    @Test
    fun doesNotOverwriteAReplacementPointerAfterAndroidCreatesTheNewProfile() {
        val android = FakeAndroid().apply {
            pointer = "12"
            afterCreate = { pointer = "11" }
        }
        val failure = assertThrows(BootstrapFailure::class.java) { install(android) }

        assertTrue(failure.message.orEmpty().contains("Created work profile user 10 but did not record the pointer"))
        assertEquals("11", android.pointer)
        assertEquals(listOf("create"), android.operations)
    }

    @Test
    fun stopsBeforePublishingWhenTheOldUserBecomesVisibleAfterCreation() {
        val android = FakeAndroid().apply {
            pointer = "12"
            afterCreate = {
                pointer = null
                users[12] = created.copy(userId = 12, enabledWorkProfileOfMain = false)
            }
        }

        refusesInstall(android)
        assertNull(android.pointer)
        assertEquals(listOf("create"), android.operations)
    }

    @Test
    fun verifiesThePointedProfilesBoundaryOwnerAdminAndQuietModeBeforeInstallingOrStarting() {
        val invalidTargets = listOf<FakeAndroid.() -> Unit>(
            { users[10] = users.getValue(10).copy(enabledWorkProfileOfMain = false) },
            { owners.remove(10) },
            { owners[10] = "another.admin/another.admin.Receiver" },
            { owners[10] = "app.tekit/app.tekit.OtherAdmin" },
            { adminActive = false },
            { users[10] = users.getValue(10).copy(quietModeEnabled = true) },
        )
        for (initialized in listOf(true, false)) {
            for (change in invalidTargets) {
                val android = pointedAndroid(initialized).apply(change)
                refusesInstall(android)
                assertEquals(emptyList<String>(), android.operations)
                assertEquals(emptyList<Int>(), android.installedPrimaryReads)
            }
        }
    }

    @Test
    fun initializedButUnavailableProfileCannotBeStartedOrReinstalled() {
        val android = pointedAndroid().apply { runningAndUnlocked = false }
        refusesInstall(android)
        assertEquals(emptyList<String>(), android.operations)
        assertEquals(emptyList<Int>(), android.installedPrimaryReads)
    }

    @Test
    fun rechecksTheExistingProfileWithoutRunningProvisioning() {
        val android = pointedAndroid()
        val profiles = ProvisionedProfile(android)
        assertEquals(10, profiles.requireExistingProfile())

        android.runningAndUnlocked = false
        assertThrows(BootstrapFailure::class.java) { profiles.requireExistingProfile() }
        android.runningAndUnlocked = true
        android.users[10] = android.users.getValue(10).copy(quietModeEnabled = true)
        assertThrows(BootstrapFailure::class.java) { profiles.requireExistingProfile() }
        android.pointer = null
        assertThrows(BootstrapFailure::class.java) { profiles.requireExistingProfile() }

        assertEquals(emptyList<String>(), android.operations)
    }

    @Test
    fun requiresTheSavedPointerToStillMatchTheSelectedProfile() {
        val android = pointedAndroid()
        val profiles = ProvisionedProfile(android)
        val primary = install(android)
        profiles.requireSelectedProfileReady(primary.userId)

        android.owners[11] = EXPECTED_PROFILE_OWNER
        android.users[11] = android.users.getValue(10).copy(userId = 11)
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
            val android = pointedAndroid()
            val profiles = ProvisionedProfile(android)
            val primary = install(android)

            android.apply(change)

            assertThrows(BootstrapFailure::class.java) { profiles.requireSelectedProfileReady(primary.userId) }
            assertEquals("10", android.pointer)
            assertEquals(listOf("install:10:false"), android.operations)
        }
    }

    @Test
    fun creationDenialAndInaccessibleServicesDoNotWriteAnything() {
        val refused = FakeAndroid().apply { refuseCreation = true }
        refusesInstall(refused)
        assertNull(refused.pointer)
        assertEquals(listOf("create"), refused.operations)

        val denied = FakeAndroid().apply { createFailure = SecurityException("permission denied") }
        refusesInstall(denied)
        assertNull(denied.pointer)
        assertEquals(emptyList<String>(), denied.operations)

        val inaccessible = FakeAndroid().apply {
            pointerFailure = IllegalStateException("settings service unavailable")
        }
        refusesInstall(inaccessible)
        assertNull(inaccessible.pointer)
        assertEquals(emptyList<String>(), inaccessible.operations)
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
        val android = pointedAndroid().apply {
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
            created = created.copy(enabledWorkProfileOfMain = false)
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
    }

    @Test
    fun rejectsAnApkMismatchBeforeRegisteringAnOwnerOrReturningTheInstalledProfile() {
        val installed = files.newFile("base.apk").apply { writeText("different APK contents") }
        for (freshProfile in listOf(true, false)) {
            val android = if (freshProfile) FakeAndroid() else pointedAndroid()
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
                readInstalledPrimary = { error("Unexpected package read") },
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

    @Test
    fun resumesAnInterruptedFirstStartUsingOnlyTheInstalledApk() {
        val android = FakeAndroid()
        val interrupted = BootstrapFailure("Interrupted before first start")
        assertEquals(interrupted, assertThrows(BootstrapFailure::class.java) {
            install(android, requireWakeLock = {
                if (android.operations.lastOrNull() == "register:10") throw interrupted
            })
        })
        val beforeRetry = listOf("create", "pointer:10", "install:10:true", "register:10")
        assertEquals(beforeRetry, android.operations)
        assertEquals("10", android.pointer)
        assertEquals(EXPECTED_PROFILE_OWNER, android.owners[10])

        assertThrows(BootstrapFailure::class.java) { ProvisionedProfile(android).requireExistingProfile() }
        assertEquals(beforeRetry, android.operations)

        assertEquals(InstalledPrimary(10, staged.path), install(android))
        assertEquals(beforeRetry + "start:10", android.operations)
        assertEquals(listOf(10, 10), android.installedPrimaryReads)
        assertEquals(1, android.preflightChecks)
        assertEquals(10, ProvisionedProfile(android).requireExistingProfile())
    }

    @Test
    fun verifiesTheInstalledBaseApkBeforeRetryingFirstStart() {
        val differentApk = files.newFile("different.apk").apply { writeText("different APK contents") }
        val invalidApks = listOf(
            null,
            InstalledPrimaryApk(differentApk.path, hasSplitApks = false),
            InstalledPrimaryApk(staged.path, hasSplitApks = true),
        )
        for (installed in invalidApks) {
            val android = pointedAndroid(initialized = false)
            if (installed == null) android.installedApks.remove(10) else android.installedApks[10] = installed
            refusesInstall(android)
            assertEquals(listOf(10), android.installedPrimaryReads)
            assertEquals(emptyList<String>(), android.operations)
        }
    }

    @Test
    fun rechecksThePendingFirstStartAfterVerifyingTheApk() {
        listOf<FakeAndroid.() -> Unit>(
            {
                owners[11] = EXPECTED_PROFILE_OWNER
                users[11] = users.getValue(10).copy(userId = 11)
                pointer = "11"
            },
            { owners.remove(10) },
            { users[10] = users.getValue(10).copy(quietModeEnabled = true) },
            { users[10] = users.getValue(10).copy(initialized = true) },
        ).forEach { change ->
            val android = pointedAndroid(initialized = false).apply { afterApkRead = change }
            refusesInstall(android)
            assertEquals(listOf(10), android.installedPrimaryReads)
            assertEquals(emptyList<String>(), android.operations)
        }
    }

    @Test
    fun rechecksThePointerAuthorityAndAvailabilityAfterRetryingFirstStart() {
        listOf<FakeAndroid.() -> Unit>(
            { pointer = "11" },
            { owners.remove(10) },
            { adminActive = false },
            { users[10] = users.getValue(10).copy(enabledWorkProfileOfMain = false) },
            { users[10] = users.getValue(10).copy(initialized = false) },
            { users[10] = users.getValue(10).copy(quietModeEnabled = true) },
            { runningAndUnlocked = false },
        ).forEach { change ->
            val android = pointedAndroid(initialized = false).apply { afterStart = change }
            refusesInstall(android)
            assertEquals(listOf("start:10"), android.operations)
            assertEquals(listOf(10), android.installedPrimaryReads)
        }
    }

    @Test
    fun aFailedFirstStartRetryDoesNotReturnAnAvailableProfile() {
        val android = pointedAndroid(initialized = false).apply { runningAndUnlocked = false }
        refusesInstall(android)
        assertEquals(listOf("start:10"), android.operations)
        assertEquals("10", android.pointer)
        assertThrows(BootstrapFailure::class.java) { ProvisionedProfile(android).requireExistingProfile() }
    }

    private fun pointedAndroid(initialized: Boolean = true): FakeAndroid = FakeAndroid().apply {
        pointer = "10"
        owners[10] = EXPECTED_PROFILE_OWNER
        users[10] = created.copy(initialized = initialized)
        installedApks[10] = InstalledPrimaryApk(staged.path, hasSplitApks = false)
    }

    private fun refusesInstall(android: FakeAndroid) {
        assertThrows(BootstrapFailure::class.java) { install(android) }
    }

    private fun install(
        android: FakeAndroid,
        sourceDir: String = staged.path,
        requireWakeLock: () -> Unit = {},
    ): InstalledPrimary =
        ProvisionedProfile(android).installPrimary(
            expectedSha256 = apkSha256(staged),
            requireWakeLock = requireWakeLock,
            preflightNewProfile = android::preflightNewProfile,
            readInstalledPrimary = android::readInstalledPrimary,
        ) { userId, fresh ->
            android.operations += "install:$userId:$fresh"
            android.installFailure?.let { throw it }
            android.installedApks[userId] = InstalledPrimaryApk(sourceDir, hasSplitApks = false)
        }

    private class FakeAndroid : ProfilePlatform {
        val operations = mutableListOf<String>()
        val users = mutableMapOf<Int, ProfileUser>()
        val owners = mutableMapOf<Int, String>()
        val installedApks = mutableMapOf<Int, InstalledPrimaryApk>()
        val installedPrimaryReads = mutableListOf<Int>()
        var created = ProfileUser(10, enabledWorkProfileOfMain = true, initialized = false, quietModeEnabled = false)
        var pointer: String? = null
        var preflightChecks = 0
        var refuseCreation = false
        var createFailure: Exception? = null
        var rejectPointerWrite = false
        var adminActive = true
        var runningAndUnlocked = true
        var registeredOwner = EXPECTED_PROFILE_OWNER
        var pointerFailure: Exception? = null
        var userInfoFailure: Exception? = null
        var preflightFailure: BootstrapFailure? = null
        var ownerRegistrationFailure: SecurityException? = null
        var installFailure: BootstrapFailure? = null
        var afterPreflight: (FakeAndroid.() -> Unit)? = null
        var afterCreate: (FakeAndroid.() -> Unit)? = null
        var afterApkRead: (FakeAndroid.() -> Unit)? = null
        var afterStart: (FakeAndroid.() -> Unit)? = null

        fun readInstalledPrimary(userId: Int): InstalledPrimaryApk {
            installedPrimaryReads += userId
            val apk = installedApks[userId] ?: throw BootstrapFailure("Primary is missing for user $userId")
            afterApkRead?.invoke(this)
            return apk
        }

        fun preflightNewProfile() {
            preflightChecks++
            preflightFailure?.let { throw it }
            afterPreflight?.invoke(this)
        }

        override fun readPointer(): String? {
            pointerFailure?.let { throw it }
            return pointer
        }

        override fun writePointer(userId: Int) {
            operations += "pointer:$userId"
            if (!rejectPointerWrite) pointer = userId.toString()
        }

        override fun createProfile(): Int? {
            createFailure?.let { throw it }
            operations += "create"
            if (refuseCreation) return null
            users[created.userId] = created
            afterCreate?.invoke(this)
            return created.userId
        }

        override fun userInfo(userId: Int): ProfileUser? {
            userInfoFailure?.let { throw it }
            return users[userId]
        }

        override fun profileOwner(userId: Int): String? = owners[userId]

        override fun isTekitAdminActive(userId: Int): Boolean = adminActive

        override fun registerProfileOwner(userId: Int) {
            operations += "register:$userId"
            ownerRegistrationFailure?.let { throw it }
            owners[userId] = registeredOwner
        }

        override fun isRunningAndUnlocked(userId: Int): Boolean =
            users[userId]?.initialized == true && runningAndUnlocked

        override fun startAndAwaitReady(userId: Int): Boolean {
            operations += "start:$userId"
            if (!runningAndUnlocked) return false
            users[userId] = users.getValue(userId).copy(initialized = true)
            afterStart?.invoke(this)
            return true
        }
    }
}
