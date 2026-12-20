package app.tekit.daemon.companion

import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSetupPostInstallTest {
    @Test
    fun everyRequiredGateSatisfiedLeavesNoProblems() {
        val problems = postInstallProblems(
            policy = DOCK_ASSISTANT_POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(assistant = EnsureTargets.ASSISTANT_COMPONENT),
        )

        assertTrue(problems.isEmpty())
    }

    @Test
    fun theMainCompanionMustBeInstalledAtTheExpectedVersion() {
        val missing = postInstallProblems(
            policy = POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(installedVersion = null),
        )
        val outdated = postInstallProblems(
            policy = POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(installedVersion = EXPECTED_VERSION - 1L),
        )
        val differentMajor = (1L shl 32) + EXPECTED_VERSION
        assertEquals(
            listOf("${Endpoints.APP_PACKAGE} is version $differentMajor, expected $EXPECTED_VERSION"),
            postInstallProblems(POLICY, EXPECTED_COMPANION, complete().copy(installedVersion = differentMajor)),
        )

        assertEquals(
            listOf("${Endpoints.APP_PACKAGE} is not installed"),
            missing,
        )
        assertEquals(
            listOf(
                "${Endpoints.APP_PACKAGE} is version " +
                    "${EXPECTED_VERSION - 1}, expected $EXPECTED_VERSION",
            ),
            outdated,
        )
    }

    @Test
    fun theAttachmentMustMatchTheMainUserCompanionBuild() {
        val unavailable = listOf(
            null,
            EXPECTED_COMPANION.copy(packageName = "com.example.other"),
            EXPECTED_COMPANION.copy(userId = 10),
            EXPECTED_COMPANION.copy(versionCode = EXPECTED_VERSION - 1),
            EXPECTED_COMPANION.copy(md5 = "fedcba9876543210fedcba9876543210"),
        )

        for (session in unavailable) {
            val problems = postInstallProblems(
                policy = POLICY,
                expectedCompanion = EXPECTED_COMPANION,
                readings = complete().copy(companionSession = session),
            )
            assertEquals(
                "Companion session $session",
                listOf(ATTACHMENT_UNAVAILABLE),
                problems,
            )
        }
    }

    @Test
    fun accessibilityAndAnExplicitlySelectedDockAssistantAreRequired() {
        val problems = postInstallProblems(
            policy = DOCK_ASSISTANT_POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(
                accessibility = false,
                assistant = "com.example.other/.Assistant",
            ),
        )

        assertEquals(
            listOf(
                "the accessibility service is not enabled",
                "the main user's assistant is com.example.other/.Assistant, " +
                    "expected ${EnsureTargets.ASSISTANT_COMPONENT}",
            ),
            problems,
        )
    }

    @Test
    fun aDisabledDockPreferenceAllowsAnUnsetOrUnrelatedAssistant() {
        for (assistant in listOf(null, "com.example.other/.Assistant")) {
            val problems = postInstallProblems(
                policy = POLICY,
                expectedCompanion = EXPECTED_COMPANION,
                readings = complete().copy(assistant = assistant),
            )

            assertTrue(problems.isEmpty())
        }
    }

    @Test
    fun aDisabledDockPreferenceRequiresTheDockAssignmentToBeCleared() {
        val problems = postInstallProblems(
            policy = POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(assistant = "${Endpoints.APP_PACKAGE}/.DockActivity"),
        )

        assertEquals(
            listOf("tekit's Dock is selected as the main user's assistant while the preference is off"),
            problems,
        )
    }

    @Test
    fun anEnabledPolicyRequiresTheMirrorToBeOne() {
        val satisfied = postInstallProblems(
            policy = POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(autoActivation = "1"),
        )
        val mismatched = postInstallProblems(
            policy = POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(autoActivation = "0"),
        )

        assertTrue(satisfied.isEmpty())
        assertEquals(
            listOf("the main user's auto activation mirror is 0, expected 1"),
            mismatched,
        )
    }

    @Test
    fun aDisabledPolicyRequiresTheMirrorToBeZero() {
        val satisfied = postInstallProblems(
            policy = POLICY.copy(autoActivation = false),
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(autoActivation = "0"),
        )
        val mismatched = postInstallProblems(
            policy = POLICY.copy(autoActivation = false),
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(autoActivation = "1"),
        )

        assertTrue(satisfied.isEmpty())
        assertEquals(
            listOf("the main user's auto activation mirror is 1, expected 0"),
            mismatched,
        )
    }

    @Test
    fun aMissingAutoActivationMirrorIsAProblemForEitherPolicy() {
        val forEnabled = postInstallProblems(
            policy = POLICY,
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(autoActivation = null),
        )
        val forDisabled = postInstallProblems(
            policy = POLICY.copy(autoActivation = false),
            expectedCompanion = EXPECTED_COMPANION,
            readings = complete().copy(autoActivation = null),
        )

        assertEquals(
            listOf("the main user's auto activation mirror is unset, expected 1"),
            forEnabled,
        )
        assertEquals(
            listOf("the main user's auto activation mirror is unset, expected 0"),
            forDisabled,
        )
    }

    @Test
    fun theReadBackRetriesUntilAnAsynchronousWriteIsVisible() {
        val sequence = listOf(complete(), complete().copy(assistant = EnsureTargets.ASSISTANT_COMPONENT))
        val sleeps = mutableListOf<Long>()
        var reads = 0

        val problems = awaitPostInstallProblems(
            timeoutMs = 1_000,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                sequence[reads - 1]
            },
            problems = { postInstallProblems(DOCK_ASSISTANT_POLICY, EXPECTED_COMPANION, it) },
        )

        assertTrue(problems.isEmpty())
        assertEquals(2, reads)
        assertEquals(listOf(200L), sleeps)
    }

    @Test
    fun theAutoActivationMirrorReadBackRetriesUntilTheWriteIsVisible() {
        val sequence = listOf(complete().copy(autoActivation = null), complete())
        val sleeps = mutableListOf<Long>()
        var reads = 0

        val problems = awaitPostInstallProblems(
            timeoutMs = 1_000,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                sequence[reads - 1]
            },
            problems = {
                postInstallProblems(
                    policy = POLICY,
                    expectedCompanion = EXPECTED_COMPANION,
                    readings = it,
                )
            },
        )

        assertTrue(problems.isEmpty())
        assertEquals(2, reads)
        assertEquals(listOf(200L), sleeps)
    }

    @Test
    fun theAutoActivationMirrorReadBackStaysBoundedWhenTheWriteNeverAppears() {
        val sleeps = mutableListOf<Long>()
        var reads = 0

        val problems = awaitPostInstallProblems(
            timeoutMs = 600,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                complete().copy(autoActivation = null)
            },
            problems = {
                postInstallProblems(
                    policy = POLICY,
                    expectedCompanion = EXPECTED_COMPANION,
                    readings = it,
                )
            },
        )

        assertEquals(
            listOf("the main user's auto activation mirror is unset, expected 1"),
            problems,
        )
        // 600ms / 200ms poll: the first read plus three bounded retries.
        assertEquals(4, reads)
        assertEquals(listOf(200L, 200L, 200L), sleeps)
    }

    @Test
    fun theReadBackStaysBoundedWhenTheGateNeverAppears() {
        val sleeps = mutableListOf<Long>()
        var reads = 0

        val problems = awaitPostInstallProblems(
            timeoutMs = 600,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                complete()
            },
            problems = { postInstallProblems(DOCK_ASSISTANT_POLICY, EXPECTED_COMPANION, it) },
        )

        assertEquals(1, problems.size)
        assertTrue(problems.single().startsWith("the main user's assistant is unset"))
        // 600ms / 200ms poll: the first read plus three bounded retries.
        assertEquals(4, reads)
        assertEquals(listOf(200L, 200L, 200L), sleeps)
    }

    @Test
    fun theReadBackWaitsForTheExpectedCompanionAttachment() {
        val olderBuild = EXPECTED_COMPANION.copy(versionCode = EXPECTED_VERSION - 1)
        val sequence = listOf(
            complete().copy(companionSession = null),
            complete().copy(companionSession = olderBuild),
            complete(),
        ).iterator()
        val sleeps = mutableListOf<Long>()

        val problems = awaitPostInstallProblems(
            timeoutMs = 1_000,
            pollMs = 200,
            sleep = { sleeps += it },
            read = sequence::next,
            problems = { postInstallProblems(POLICY, EXPECTED_COMPANION, it) },
        )

        assertTrue(problems.isEmpty())
        assertEquals(listOf(200L, 200L), sleeps)
    }

    @Test
    fun theReadBackReportsAnUnavailableCompanionAttachmentWhenTheWindowEnds() {
        val sleeps = mutableListOf<Long>()
        var reads = 0

        val problems = awaitPostInstallProblems(
            timeoutMs = 600,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                complete().copy(companionSession = null)
            },
            problems = { postInstallProblems(POLICY, EXPECTED_COMPANION, it) },
        )

        assertEquals(listOf(ATTACHMENT_UNAVAILABLE), problems)
        assertEquals(4, reads)
        assertEquals(listOf(200L, 200L, 200L), sleeps)
    }

    @Test
    fun aSatisfiedReadBackDoesNotWait() {
        var reads = 0
        val sleeps = mutableListOf<Long>()

        val problems = awaitPostInstallProblems(
            timeoutMs = 1_000,
            pollMs = 200,
            sleep = { sleeps += it },
            read = {
                reads += 1
                complete()
            },
            problems = { postInstallProblems(POLICY, EXPECTED_COMPANION, it) },
        )

        assertTrue(problems.isEmpty())
        assertEquals(1, reads)
        assertTrue(sleeps.isEmpty())
    }

    private fun complete(): PostInstallReadings = PostInstallReadings(
        installedVersion = EXPECTED_VERSION.toLong(),
        accessibility = true,
        assistant = null,
        autoActivation = "1",
        companionSession = EXPECTED_COMPANION,
    )

    private companion object {
        const val EXPECTED_VERSION = 42
        const val ATTACHMENT_UNAVAILABLE = "the expected Main User Companion attachment is unavailable"
        val POLICY = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = false,
            allowBluetooth = false,
            autoActivation = true,
            alwaysRunApps = emptyList(),
        )
        val DOCK_ASSISTANT_POLICY = POLICY.copy(dockAssistant = true)
        val EXPECTED_COMPANION = CompanionSessionIdentity(
            packageName = Endpoints.APP_PACKAGE,
            userId = Endpoints.USER_ID,
            versionCode = EXPECTED_VERSION,
            md5 = "0123456789abcdef0123456789abcdef",
        )
    }
}
