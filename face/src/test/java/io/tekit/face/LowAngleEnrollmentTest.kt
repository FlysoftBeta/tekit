package io.tekit.face

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LowAngleEnrollmentTest {
    private val box = FaceBox(0f, 0f, 100f, 100f)

    @Test
    fun requiresTwoOwnerMatchesAndEightFramesBeforeSavingAConsistentCluster() {
        val capture = LowAngleEnrollment(0.74f)
        capture.observe(box, 0)
        capture.confirmOwner(FaceResult.OWNER, 0)
        assertFalse(capture.authorized)
        capture.observe(box, 500)
        capture.confirmOwner(FaceResult.OWNER, 500)
        assertTrue(capture.authorized)
        assertFalse(capture.capturing)
        capture.beginCapture()

        for (index in 0..6) {
            val time = 1000L + index * 500
            capture.observe(box, time)
            val embedding = if (index == 3) floatArrayOf(0f, 1f) else floatArrayOf(1f, 0f)
            assertFalse(capture.offer(embedding, time))
        }
        capture.observe(box, 4500)
        assertTrue(capture.offer(floatArrayOf(1f, 0f), 4500))
        assertEquals(7, capture.completedTemplates().size)
        assertTrue(capture.completedTemplates().all { it.embedding[0] == 1f })
    }

    @Test
    fun losingContinuityRequiresFreshOwnerVerificationAndDropsPendingSamples() {
        val capture = LowAngleEnrollment(0.74f)
        capture.observe(box, 0)
        capture.confirmOwner(FaceResult.OWNER, 0)
        capture.observe(box, 500)
        capture.confirmOwner(FaceResult.OWNER, 500)
        capture.beginCapture()
        val sample = floatArrayOf(1f, 0f)
        capture.observe(box, 1000)
        capture.offer(sample, 1000)
        capture.observe(FaceBox(200f, 0f, 300f, 100f), 1500)
        assertFalse(capture.authorized)
        assertEquals(0, capture.progress.accepted)
        assertTrue(sample.all { it == 0f })
    }
}
