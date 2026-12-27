package io.tekit.face

import org.junit.Assert.assertEquals
import org.junit.Test

class TheftRiskPolicyTest {
    private val close = face(500f, 180f)
    private val far = face(720f, 65f)

    @Test
    fun passersbyAndBriefCloseAppearancesNeverReachVerification() {
        val policy = TheftRiskPolicy(ProximitySettings())
        val outcomes = (0L..2000L step 250).map { time ->
            policy.evaluate(listOf(far), 1000, 1000, time, null, ::unexpectedVerification)
        }
        assertEquals(setOf(FaceResult.NO_CANDIDATE), outcomes.toSet())
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(close, far), 1000, 1000, 2250, null, ::unexpectedVerification))
        assertEquals(FaceResult.NO_CANDIDATE,
            policy.evaluate(listOf(far), 1000, 1000, 2500, null, ::unexpectedVerification))
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(close, far), 1000, 1000, 2750, null, ::unexpectedVerification))
    }

    @Test
    fun sustainedCloseNonMatchRequestsARecheckAfterTheConfirmationWindow() {
        val policy = TheftRiskPolicy(ProximitySettings())
        for (time in 0L until 1500L step 250) {
            assertEquals(FaceResult.OBSERVING,
                policy.evaluate(listOf(close, far), 1000, 1000, time, null, ::unexpectedVerification))
        }
        val verify: (FaceDetection) -> FaceResult = {
            assertEquals(close, it)
            FaceResult.NON_MATCH
        }
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(close, far), 1000, 1000, 1500, null, verify))
        assertEquals(FaceObservation.CONFIRMING_NON_MATCH, policy.observation)
        for (time in listOf(1750L, 2000L, 2250L, 2500L)) {
            assertEquals(FaceResult.OBSERVING,
                policy.evaluate(listOf(close, far), 1000, 1000, time, null, verify))
        }
        assertEquals(FaceResult.RECHECK_REQUIRED,
            policy.evaluate(listOf(close, far), 1000, 1000, 2700, null, verify))
        assertEquals(FaceResult.OWNER,
            policy.evaluate(listOf(close, far), 1000, 1000, 3000, null) { FaceResult.OWNER })
    }

    @Test
    fun ambiguousTracksAndCaptureGapsRestartTheDwell() {
        val policy = TheftRiskPolicy(ProximitySettings())
        val other = face(775f, 180f)
        for (time in 0L until 1500L step 250) {
            policy.evaluate(listOf(close), 1000, 1000, time, null, ::unexpectedVerification)
        }
        assertEquals(FaceResult.AMBIGUOUS,
            policy.evaluate(listOf(close, other), 1000, 1000, 1500, null, ::unexpectedVerification))
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(other), 1000, 1000, 1750, null, ::unexpectedVerification))
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(other), 1000, 1000, 2750, null, ::unexpectedVerification))
        assertEquals(FaceObservation.PROXIMITY_INTERRUPTED, policy.observation)
    }

    @Test
    fun depthProviderDoesNotTreatMissingOrDistantDepthAsClose() {
        val policy = TheftRiskPolicy(ProximitySettings())
        for (time in 0L..2000L step 250) {
            policy.evaluate(listOf(close), 1000, 1000, time,
                { if (time % 500 == 0L) null else 0.8f }, ::unexpectedVerification)
        }
    }

    @Test
    fun insufficientEvidenceBreaksTheNonMatchSequence() {
        val policy = TheftRiskPolicy(ProximitySettings())
        for (time in 0L until 1500L step 250) {
            policy.evaluate(listOf(close), 1000, 1000, time, null, ::unexpectedVerification)
        }
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(close), 1000, 1000, 1500, null) { FaceResult.NON_MATCH })
        assertEquals(FaceResult.INSUFFICIENT_EVIDENCE,
            policy.evaluate(listOf(close), 1000, 1000, 1750, null) { FaceResult.INSUFFICIENT_EVIDENCE })
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(close), 1000, 1000, 2000, null) { FaceResult.NON_MATCH })
        assertEquals(FaceResult.OWNER,
            policy.evaluate(listOf(close), 1000, 1000, 2250, null) { FaceResult.OWNER })
    }

    @Test
    fun verifiedOwnerStaysOnTheSameTrackAcrossAngleChanges() {
        val policy = TheftRiskPolicy(ProximitySettings())
        for (time in 0L until 1500L step 250) {
            policy.evaluate(listOf(close), 1000, 1000, time, null, ::unexpectedVerification)
        }
        for (time in listOf(1500L, 2000L)) {
            assertEquals(FaceResult.OBSERVING,
                policy.evaluate(listOf(close), 1000, 1000, time, null) { FaceResult.NON_MATCH })
        }
        assertEquals(FaceResult.OWNER,
            policy.evaluate(listOf(close), 1000, 1000, 2500, null) { FaceResult.OWNER })
        val adjustedAngle = face(520f, 165f)
        assertEquals(FaceResult.OWNER_TRACKED,
            policy.evaluate(listOf(adjustedAngle), 1000, 1000, 2700, null) { FaceResult.NON_MATCH })
        assertEquals(FaceResult.OWNER_TRACKED,
            policy.evaluate(listOf(adjustedAngle), 1000, 1000, 3200, null) { FaceResult.INSUFFICIENT_EVIDENCE })
        assertEquals(FaceResult.NO_CANDIDATE,
            policy.evaluate(emptyList(), 1000, 1000, 3500, null, ::unexpectedVerification))
        for (time in 3750L until 5250L step 250) {
            assertEquals(FaceResult.OBSERVING,
                policy.evaluate(listOf(adjustedAngle), 1000, 1000, time, null, ::unexpectedVerification))
        }
        assertEquals(FaceResult.OBSERVING,
            policy.evaluate(listOf(adjustedAngle), 1000, 1000, 5250, null) { FaceResult.NON_MATCH })
    }

    private fun unexpectedVerification(face: FaceDetection): FaceResult =
        error("The proximity gate admitted ${face.box}")

    private fun face(x: Float, eyeSpan: Float) = FaceDetection(
        FaceBox(x - eyeSpan, 300f, x + eyeSpan, 670f),
        listOf(Point(x - eyeSpan / 2, 430f), Point(x + eyeSpan / 2, 430f),
            Point(x, 470f), Point(x - 20, 530f), Point(x + 20, 530f)),
        0.99f,
    )
}
