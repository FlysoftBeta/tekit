package io.tekit.face

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnlockPolicyTest {
    @Test
    fun slowFramesCanCompleteConfirmation() {
        val policy = UnlockPolicy()
        assertEquals(FaceResult.OBSERVING, policy.evaluate(FaceResult.OWNER, 1000))
        assertEquals(FaceResult.OWNER, policy.evaluate(FaceResult.OWNER, 2750))
    }

    @Test
    fun interveningFailureOrLongGapRequiresAFreshMatch() {
        val policy = UnlockPolicy()
        assertEquals(FaceResult.OBSERVING, policy.evaluate(FaceResult.OWNER, 0))
        assertEquals(FaceResult.PRESENTATION_REJECTED,
            policy.evaluate(FaceResult.PRESENTATION_REJECTED, 900))
        assertEquals(FaceResult.OBSERVING, policy.evaluate(FaceResult.OWNER, 1700))
        assertEquals(FaceResult.OBSERVING, policy.evaluate(FaceResult.OWNER, 4701))
        assertEquals(FaceResult.OWNER, policy.evaluate(FaceResult.OWNER, 5701))
    }

    @Test
    fun ongoingChecksReachTheDeadline() {
        val policy = UnlockPolicy()
        assertFalse(policy.timedOut(1000))
        assertFalse(policy.timedOut(12999))
        assertTrue(policy.timedOut(13000))
    }
}
