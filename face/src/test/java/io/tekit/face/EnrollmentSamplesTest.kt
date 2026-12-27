package io.tekit.face

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrollmentSamplesTest {
    @Test
    fun guidedCaptureCollectsFrontalAnchorsThenBothSides() {
        val samples = anchored()
        assertEquals(EnrollmentPose.LEFT, samples.progress.pose)
        assertFalse(samples.poseMatches(0f))
        assertFalse(samples.poseMatches(-0.2f))
        assertTrue(samples.poseMatches(0.2f))
        assertEquals(EnrollmentStep.SAMPLE_ACCEPTED, samples.offer(floatArrayOf(0.7f, 0.71414286f), 6000))
        assertEquals(EnrollmentPose.RIGHT, samples.progress.pose)
        assertTrue(samples.poseMatches(-0.2f))
        assertEquals(EnrollmentStep.COMPLETE, samples.offer(floatArrayOf(0.7f, -0.71414286f), 8000))
        assertEquals(5, samples.completedTemplates().size)
    }

    @Test
    fun uncertainFrameIsSkippedAndCannotEnterTheTemplate() {
        val samples = anchored()
        val outlier = floatArrayOf(0.1f, 0.9949874f)
        assertEquals(EnrollmentStep.SAMPLE_NOT_MATCHED, samples.offer(outlier, 4250))
        assertEquals(3, samples.progress.accepted)
        assertEquals(EnrollmentPose.LEFT, samples.progress.pose)
        assertTrue(outlier.all { it == 0f })
    }

    @Test
    fun oneMatchingAnchorCannotAdmitASideSample() {
        val samples = EnrollmentSamples(matchThreshold = 0.74f, sideThreshold = 0.62f)
        samples.offer(floatArrayOf(1f, 0f), 0)
        samples.offer(floatArrayOf(0.8f, 0.6f), 250)
        samples.offer(floatArrayOf(0.8f, 0.6f), 500)
        assertEquals(EnrollmentPose.LEFT, samples.progress.pose)
        assertEquals(EnrollmentStep.SAMPLE_NOT_MATCHED, samples.offer(floatArrayOf(0.8f, -0.6f), 750))
        assertEquals(3, samples.progress.accepted)
    }

    @Test
    fun lostTrackRequiresAFrontalRecheckBeforeSideCaptureResumes() {
        val samples = anchored()
        samples.interrupt(EnrollmentStep.WAITING_FOR_FACE)
        assertEquals(3, samples.progress.accepted)
        assertEquals(EnrollmentPose.FRONT, samples.progress.pose)
        assertTrue(samples.progress.reconnecting)
        assertEquals(EnrollmentStep.SAMPLE_NOT_MATCHED, samples.offer(floatArrayOf(0f, 1f), 4250))
        assertEquals(EnrollmentStep.FOLLOW_GUIDE, samples.offer(floatArrayOf(1f, 0f), 4500))
        assertEquals(3, samples.progress.accepted)
        assertEquals(EnrollmentPose.LEFT, samples.progress.pose)
        assertFalse(samples.progress.reconnecting)
    }

    @Test
    fun timeoutClearsExpiredTemplates() {
        val samples = anchored()
        samples.expireIfIdle(24000)
        assertEquals(3, samples.progress.accepted)
        samples.expireIfIdle(24001)
        assertEquals(0, samples.progress.accepted)
        assertTrue(samples.progress.timedOut)
    }

    @Test
    fun yawHintUsesTheEyeLineWhenTheFrameIsTilted() {
        val face = FaceDetection(
            box = FaceBox(0f, 0f, 100f, 100f),
            landmarks = listOf(Point(10f, 20f), Point(50f, 50f), Point(26f, 57f)),
            confidence = 1f,
        )
        assertEquals(0.20f, face.yawHint(), 0.0001f)
        val samples = anchored()
        assertTrue(samples.poseMatches(face.yawHint()))
        assertFalse(samples.poseMatches(Float.NaN))
    }

    @Test
    fun aNearZeroYawWithLowPitchDoesNotSupportANonMatch() {
        fun face(noseY: Float) = FaceDetection(
            box = FaceBox(0f, 0f, 120f, 150f),
            landmarks = listOf(Point(10f, 40f), Point(110f, 40f), Point(65f, noseY)),
            confidence = 0.99f,
        )
        assertTrue(face(83f).suitableForNonMatch())
        assertFalse(face(58f).suitableForNonMatch())
    }

    private fun anchored() = EnrollmentSamples(matchThreshold = 0.74f, sideThreshold = 0.62f).apply {
        for (time in 0L..4000L step 2000) {
            assertEquals(EnrollmentPose.FRONT, progress.pose)
            assertTrue(poseMatches(0f))
            expireIfIdle(time)
            offer(floatArrayOf(1f, 0f), time)
        }
    }
}
