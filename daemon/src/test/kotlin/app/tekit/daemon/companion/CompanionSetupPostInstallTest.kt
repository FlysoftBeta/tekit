package app.tekit.daemon.companion

import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSetupPostInstallTest {
    @Test
    fun everyRequiredGateSatisfiedLeavesNoProblems() {
        val problems = postInstallProblems(
            autoActivation = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete(),
        )

        assertTrue(problems.isEmpty())
    }

    @Test
    fun theMainCompanionMustBeInstalledAtTheExpectedVersion() {
        val missing = postInstallProblems(
            autoActivation = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(installedVersion = null),
        )
        val outdated = postInstallProblems(
            autoActivation = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(installedVersion = EXPECTED_VERSION - 1),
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
    fun accessibilityAndAssistantAreAlwaysRequired() {
        val problems = postInstallProblems(
            autoActivation = true,
            expectedVersion = EXPECTED_VERSION,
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
    fun anEnabledPolicyRequiresTheMirrorToBeOne() {
        val satisfied = postInstallProblems(
            autoActivation = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(autoActivation = "1"),
        )
        val mismatched = postInstallProblems(
            autoActivation = true,
            expectedVersion = EXPECTED_VERSION,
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
            autoActivation = false,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(autoActivation = "0"),
        )
        val mismatched = postInstallProblems(
            autoActivation = false,
            expectedVersion = EXPECTED_VERSION,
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
            autoActivation = true,
            expectedVersion = EXPECTED_VERSION,
            readings = complete().copy(autoActivation = null),
        )
        val forDisabled = postInstallProblems(
            autoActivation = false,
            expectedVersion = EXPECTED_VERSION,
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
        val sequence = listOf(complete().copy(assistant = null), complete())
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
            problems = { postInstallProblems(true, EXPECTED_VERSION, it) },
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
                    autoActivation = true,
                    expectedVersion = EXPECTED_VERSION,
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
                    autoActivation = true,
                    expectedVersion = EXPECTED_VERSION,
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
                complete().copy(assistant = null)
            },
            problems = { postInstallProblems(true, EXPECTED_VERSION, it) },
        )

        assertEquals(1, problems.size)
        assertTrue(problems.single().startsWith("the main user's assistant is unset"))
        // 600ms / 200ms poll: the first read plus three bounded retries.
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
            problems = { postInstallProblems(true, EXPECTED_VERSION, it) },
        )

        assertTrue(problems.isEmpty())
        assertEquals(1, reads)
        assertTrue(sleeps.isEmpty())
    }

    private fun complete(): PostInstallReadings = PostInstallReadings(
        installedVersion = EXPECTED_VERSION,
        accessibility = true,
        assistant = EnsureTargets.ASSISTANT_COMPONENT,
        autoActivation = "1",
    )

    private companion object {
        const val EXPECTED_VERSION = 42
    }
}
