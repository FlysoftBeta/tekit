package io.tekit.face

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrollmentSamplesTest {
    @Test
    fun slowInferenceAndBriefTrackingLossStillAllowEnrollment() {
        val samples = EnrollmentSamples(5, 0.74f)
        for ((index, time) in (0L..8000L step 2000).withIndex()) {
            samples.expireIfIdle(time)
            samples.report(EnrollmentStep.WAITING_FOR_FACE)
            assertEquals(index, samples.progress.accepted)
            assertTrue(samples.readyForSample(time))
            samples.offer(floatArrayOf(1f, 0f), time)
        }
        assertEquals(EnrollmentStep.COMPLETE, samples.progress.step)
        assertEquals(5, samples.completedTemplates().size)
        samples.releaseTemplates()
        assertEquals(5, samples.progress.accepted)
    }

    @Test
    fun differentFaceRestartsWithoutAddingTheMismatchedSample() {
        val samples = EnrollmentSamples(5, 0.74f)
        val first = floatArrayOf(1f, 0f)
        val other = floatArrayOf(0f, 1f)
        samples.offer(first, 0)
        assertEquals(EnrollmentStep.DIFFERENT_FACE, samples.offer(other, 500))
        assertEquals(0, samples.progress.accepted)
        assertEquals(EnrollmentRestart.DIFFERENT_FACE, samples.progress.lastRestart)
        assertTrue(first.all { it == 0f } && other.all { it == 0f })
    }

    @Test
    fun restartReasonPersistsAsFreshSamplesAreAccepted() {
        val samples = EnrollmentSamples(5, 0.74f)
        samples.offer(floatArrayOf(1f, 0f), 0)
        samples.expireIfIdle(15001)
        assertEquals(0, samples.progress.accepted)
        samples.offer(floatArrayOf(1f, 0f), 15001)
        assertEquals(EnrollmentRestart.SAMPLE_TIMEOUT, samples.progress.lastRestart)
        samples.report(EnrollmentStep.PRESENTATION_REJECTED, EnrollmentRestart.PRESENTATION_REJECTED)
        assertEquals(0, samples.progress.accepted)
        assertEquals(EnrollmentRestart.PRESENTATION_REJECTED, samples.progress.lastRestart)
    }
}
