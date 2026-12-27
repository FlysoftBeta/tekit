package io.tekit.face

enum class EnrollmentStep {
    WAITING_FOR_FACE, MULTIPLE_FACES, LOW_QUALITY, PRESENTATION_REJECTED,
    DIFFERENT_FACE, WAITING_FOR_NEXT_SAMPLE, SAMPLE_ACCEPTED, COMPLETE,
}

enum class EnrollmentRestart { SAMPLE_TIMEOUT, MULTIPLE_FACES, PRESENTATION_REJECTED, DIFFERENT_FACE }

data class EnrollmentProgress(
    val accepted: Int,
    val required: Int,
    val step: EnrollmentStep,
    val lastRestart: EnrollmentRestart?,
)

/** Enrollment continuity is based on verified samples, independently of the camera frame rate. */
internal class EnrollmentSamples(private val required: Int, private val matchThreshold: Float) {
    private val samples = mutableListOf<FloatArray>()
    private var lastSampleAt = -1L
    private var lastRestart: EnrollmentRestart? = null
    private var step = EnrollmentStep.WAITING_FOR_FACE

    val progress get() = EnrollmentProgress(
        if (step == EnrollmentStep.COMPLETE) required else samples.size,
        required, step, lastRestart,
    )

    fun expireIfIdle(time: Long) {
        if (lastSampleAt >= 0 && time - lastSampleAt > 15_000) {
            restart(EnrollmentRestart.SAMPLE_TIMEOUT)
        }
    }

    fun readyForSample(time: Long) = lastSampleAt < 0 || time - lastSampleAt >= 250

    fun report(step: EnrollmentStep, reason: EnrollmentRestart? = null) {
        if (reason != null) restart(reason)
        this.step = step
    }

    fun offer(embedding: FloatArray, time: Long): EnrollmentStep {
        if (samples.firstOrNull()?.let { similarity(embedding, it) < matchThreshold } == true) {
            embedding.fill(0f)
            report(EnrollmentStep.DIFFERENT_FACE, EnrollmentRestart.DIFFERENT_FACE)
        } else {
            samples += embedding
            lastSampleAt = time
            step = if (samples.size == required) EnrollmentStep.COMPLETE else EnrollmentStep.SAMPLE_ACCEPTED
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
        step = EnrollmentStep.WAITING_FOR_FACE
    }

    private fun restart(reason: EnrollmentRestart) {
        if (samples.isNotEmpty()) lastRestart = reason
        discard()
    }
}
