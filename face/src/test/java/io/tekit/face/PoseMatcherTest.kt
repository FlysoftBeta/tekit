package io.tekit.face

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class PoseMatcherTest {
    @Test
    fun fallsBackForLegacyTemplatesAndQueriesWithSparsePoseCoverage() {
        val probe = floatArrayOf(1f, 0f)
        val front = FacePose(0f, 0.5f)
        val side = FacePose(0.4f, 0.5f)
        val legacy = listOf(FaceTemplate(probe), FaceTemplate(floatArrayOf(0f, 1f), front))
        assertEquals(1f, PoseMatcher.prototype(probe, front, legacy))

        val labeled = listOf(FaceTemplate(probe, side), FaceTemplate(floatArrayOf(0f, 1f), front))
        assertEquals(1f, PoseMatcher.prototype(probe, front, labeled))
    }

    @Test
    fun routesToNearbyViewsWhenAtLeastTwoAreAvailable() {
        val front = FacePose(0f, 0.5f)
        val low = FacePose(0.2f, 0.1f)
        val probe = floatArrayOf(1f, 0f)
        val templates = listOf(FaceTemplate(probe, front), FaceTemplate(floatArrayOf(0.6f, 0.8f), low),
            FaceTemplate(floatArrayOf(0.6f, 0.8f), low))
        assertEquals(1f, PoseMatcher.maximum(probe, templates))
        assertEquals(0.6f, PoseMatcher.neighbors(probe, low, templates))
    }

    @Test
    fun nearbyCorroboratingSamplesCanProduceABetterPrototype() {
        val pose = FacePose(0.2f, 0.5f)
        val probe = floatArrayOf(1f, 0f)
        val templates = listOf(FaceTemplate(floatArrayOf(0.95f, 0.3122499f), pose),
            FaceTemplate(floatArrayOf(0.95f, -0.3122499f), pose))
        assertTrue(checkNotNull(PoseMatcher.sideAugmented(probe, pose, templates)) >
            checkNotNull(PoseMatcher.maximum(probe, templates)))
        val lowAngle = FacePose(0.2f, 0.25f)
        assertEquals(PoseMatcher.maximum(probe, templates), PoseMatcher.sideAugmented(probe, lowAngle, templates))
    }

    @Test
    fun readsLegacyPayloadsAndRoundTripsPoseMetadata() {
        val original = FloatArray(128).apply { this[0] = 1f }
        val legacy = ByteBuffer.allocate(5 * 128 * Float.SIZE_BYTES).apply {
            repeat(5) { original.forEach { putFloat(it) } }
        }.array()
        val old = TemplatePayload.decode(legacy, 5..5)
        assertEquals(5, old.size)
        assertNull(old.first().pose)
        assertArrayEquals(original, old.first().embedding, 0f)

        val pose = FacePose(-0.12f, 0.2f)
        val encoded = TemplatePayload.encode(List(5) { FaceTemplate(original, pose) })
        val updated = TemplatePayload.decode(encoded, 5..5)
        assertEquals(pose, updated.first().pose)
        assertArrayEquals(original, updated.first().embedding, 0f)
    }
}
