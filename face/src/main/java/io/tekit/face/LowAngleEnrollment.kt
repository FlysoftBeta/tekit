package io.tekit.face

import kotlin.math.abs

enum class LowAngleStep { VERIFY_OWNER, MOVE_TO_LOW_ANGLE, COLLECTING, COMPLETE }

data class LowAngleProgress(
    val step: LowAngleStep,
    val accepted: Int,
    val minimumFrames: Int,
    val consistent: Int,
)

internal fun FaceDetection.supportsSupplementalCrop(): Boolean =
    abs(yawHint()) <= 0.50f && pitchHint() in -0.22f..0.75f

internal class LowAngleEnrollment(private val matchThreshold: Float) {
    private val candidates = mutableListOf<FaceTemplate>()
    private var previousBox: FaceBox? = null
    private var lastObservation = -1L
    private var lastAccepted = -1L
    private var authorizedAt = -1L
    private var ownerMatches = 0
    private var selected = emptyList<FaceTemplate>()
    private var step = LowAngleStep.VERIFY_OWNER

    val authorized get() = authorizedAt >= 0
    val capturing get() = step == LowAngleStep.COLLECTING
    val progress get() = LowAngleProgress(step, candidates.size, MIN_FRAMES, selected.size)

    fun observe(box: FaceBox, time: Long) {
        val previous = previousBox
        if ((authorized && time - authorizedAt > 30_000) ||
            (previous != null && (time - lastObservation > 2200 || previous.overlap(box) < 0.20f))
        ) {
            reset()
        }
        previousBox = box
        lastObservation = time
    }

    fun confirmOwner(result: FaceResult, time: Long) {
        check(!authorized)
        ownerMatches = if (result == FaceResult.OWNER) ownerMatches + 1 else 0
        if (ownerMatches >= 2) {
            authorizedAt = time
            step = LowAngleStep.MOVE_TO_LOW_ANGLE
        }
    }

    fun ready(time: Long) = lastAccepted < 0 || time - lastAccepted >= 250

    fun beginCapture() {
        if (step == LowAngleStep.MOVE_TO_LOW_ANGLE) step = LowAngleStep.COLLECTING
    }

    fun offer(embedding: FloatArray, time: Long, pose: FacePose? = null): Boolean {
        check(authorized && capturing && ready(time))
        if (candidates.size == 16) candidates.removeAt(0).embedding.fill(0f)
        candidates += FaceTemplate(embedding, pose)
        lastAccepted = time
        step = LowAngleStep.COLLECTING
        if (candidates.size < MIN_FRAMES) return false

        // Pick a mutually corroborated cluster rather than trusting the first crop.
        val cluster = candidates.map { anchor ->
            candidates.filter { similarity(anchor.embedding, it.embedding) >= matchThreshold }
        }.maxBy { it.size }
        selected = cluster.filter { sample ->
            cluster.count { it !== sample && similarity(sample.embedding, it.embedding) >= matchThreshold } >= 2
        }.takeLast(MAX_TEMPLATES)
        if (selected.size < MIN_TEMPLATES) return false
        step = LowAngleStep.COMPLETE
        return true
    }

    fun completedTemplates(): List<FaceTemplate> {
        check(step == LowAngleStep.COMPLETE)
        return selected
    }

    fun releaseTemplates() {
        candidates.filter { candidate -> selected.none { it === candidate } }.forEach { it.embedding.fill(0f) }
        candidates.clear()
        selected = emptyList()
    }

    fun reset() {
        candidates.forEach { it.embedding.fill(0f) }
        candidates.clear()
        selected = emptyList()
        previousBox = null
        lastObservation = -1
        lastAccepted = -1
        authorizedAt = -1
        ownerMatches = 0
        step = LowAngleStep.VERIFY_OWNER
    }

    companion object {
        private const val MIN_FRAMES = 8
        const val MIN_TEMPLATES = 5
        const val MAX_TEMPLATES = 8
    }
}
