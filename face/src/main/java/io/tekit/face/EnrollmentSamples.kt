package io.tekit.face

enum class EnrollmentPose { FRONT, LEFT, RIGHT }

enum class EnrollmentStep {
    WAITING_FOR_FACE, MULTIPLE_FACES, LOW_QUALITY, PRESENTATION_REJECTED,
    SAMPLE_NOT_MATCHED, FOLLOW_GUIDE, SAMPLE_ACCEPTED, COMPLETE,
}

data class EnrollmentProgress(
    val accepted: Int,
    val required: Int,
    val step: EnrollmentStep,
    val pose: EnrollmentPose,
    val reconnecting: Boolean,
    val timedOut: Boolean,
)

/** Signed horizontal nose position along the eye line of an unmirrored face. */
internal fun FaceDetection.yawHint(): Float {
    val (firstEye, secondEye, nose) = landmarks
    val dx = secondEye.x - firstEye.x
    val dy = secondEye.y - firstEye.y
    return ((nose.x - firstEye.x) * dx + (nose.y - firstEye.y) * dy) /
        (dx * dx + dy * dy) - 0.5f
}

internal fun FaceDetection.isFrontal() = yawHint() in -0.12f..0.12f

internal class EnrollmentSamples(
    private val matchThreshold: Float,
    private val sideThreshold: Float,
) {
    private val samples = mutableListOf<FloatArray>()
    private var lastSampleAt = -1L
    private var previousBox: FaceBox? = null
    private var reconnecting = false
    private var timedOut = false
    private var step = EnrollmentStep.WAITING_FOR_FACE

    val progress get() = EnrollmentProgress(
        if (step == EnrollmentStep.COMPLETE) SAMPLE_COUNT else samples.size,
        SAMPLE_COUNT, step, expectedPose, reconnecting, timedOut,
    )

    private val expectedPose get() = when {
        reconnecting || samples.size < FRONT_COUNT -> EnrollmentPose.FRONT
        samples.size == FRONT_COUNT -> EnrollmentPose.LEFT
        else -> EnrollmentPose.RIGHT
    }

    fun expireIfIdle(time: Long) {
        if (lastSampleAt >= 0 && time - lastSampleAt > 20_000) {
            discard()
            timedOut = true
        }
    }

    fun observe(box: FaceBox) {
        if (samples.isNotEmpty() && previousBox?.overlap(box)?.let { it >= 0.25f } != true) {
            reconnecting = true
        }
        previousBox = box
    }

    fun interrupt(reason: EnrollmentStep) {
        previousBox = null
        reconnecting = samples.isNotEmpty()
        report(reason)
    }

    fun readyForSample(time: Long) = lastSampleAt < 0 || time - lastSampleAt >= 250

    fun poseMatches(yaw: Float) = when (expectedPose) {
        EnrollmentPose.FRONT -> yaw in -0.12f..0.12f
        EnrollmentPose.LEFT -> yaw in 0.15f..0.34f
        EnrollmentPose.RIGHT -> yaw in -0.34f..-0.15f
    }

    fun report(step: EnrollmentStep) {
        this.step = step
    }

    fun offer(embedding: FloatArray, time: Long): EnrollmentStep {
        val frontal = reconnecting || samples.size < FRONT_COUNT
        val anchors = samples.take(FRONT_COUNT)
        val threshold = if (frontal) matchThreshold else sideThreshold
        val matches = anchors.count { similarity(embedding, it) >= threshold }
        if (matches < minOf(anchors.size, 2)) {
            embedding.fill(0f)
            report(EnrollmentStep.SAMPLE_NOT_MATCHED)
        } else if (reconnecting) {
            embedding.fill(0f)
            reconnecting = false
            report(EnrollmentStep.FOLLOW_GUIDE)
        } else {
            samples += embedding
            lastSampleAt = time
            report(if (samples.size == SAMPLE_COUNT) EnrollmentStep.COMPLETE else EnrollmentStep.SAMPLE_ACCEPTED)
        }
        return step
    }

    fun completedTemplates(): List<FloatArray> {
        check(step == EnrollmentStep.COMPLETE)
        return samples.toList()
    }

    fun releaseTemplates() = samples.clear()

    fun discard() {
        samples.forEach { it.fill(0f) }
        samples.clear()
        lastSampleAt = -1L
        previousBox = null
        reconnecting = false
        timedOut = false
        step = EnrollmentStep.WAITING_FOR_FACE
    }

    companion object {
        private const val FRONT_COUNT = 3
        const val SAMPLE_COUNT = 5
    }
}
