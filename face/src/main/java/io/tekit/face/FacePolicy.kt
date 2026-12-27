package io.tekit.face

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Point(val x: Float, val y: Float)

data class FaceBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2

    internal fun overlap(other: FaceBox): Float {
        val intersection = max(0f, min(right, other.right) - max(left, other.left)) *
            max(0f, min(bottom, other.bottom) - max(top, other.top))
        return intersection / (width * height + other.width * other.height - intersection)
    }
}

/** Coordinates refer to the upright, unmirrored source frame, in pixels. */
data class FaceDetection(val box: FaceBox, val landmarks: List<Point>, val confidence: Float) {
    internal val eyeSpan get() = hypot(
        landmarks[0].x - landmarks[1].x,
        landmarks[0].y - landmarks[1].y,
    )
}

enum class FaceResult {
    NO_CANDIDATE, OBSERVING, AMBIGUOUS, INSUFFICIENT_EVIDENCE,
    OWNER, OWNER_TRACKED, NON_MATCH, PRESENTATION_REJECTED, RECHECK_REQUIRED, ENROLLING, ENROLLED, TIMED_OUT,
}

enum class FaceObservation { CONFIRMING_OWNER, CHECKING_PROXIMITY, PROXIMITY_INTERRUPTED, CONFIRMING_NON_MATCH }

internal class UnlockPolicy {
    private var startedAt: Long? = null
    private var previousMatchAt: Long? = null

    fun timedOut(time: Long): Boolean {
        val start = startedAt ?: time.also { startedAt = it }
        return time - start >= 12_000
    }

    fun evaluate(result: FaceResult, time: Long): FaceResult {
        if (result != FaceResult.OWNER) {
            previousMatchAt = null
            return result
        }
        val previous = previousMatchAt
        previousMatchAt = time
        return if (previous != null && time - previous <= 3000) FaceResult.OWNER else FaceResult.OBSERVING
    }
}

/** Eye span is a fraction of the shorter image edge for the configured camera and crop. */
data class ProximitySettings(
    val enterEyeSpan: Float = 0.16f,
    val exitEyeSpan: Float = 0.13f,
    val dwellMillis: Long = 1500,
    val maximumGapMillis: Long = 750,
    val minimumFrames: Int = 4,
    val enterDepthMeters: Float = 0.45f,
    val exitDepthMeters: Float = 0.55f,
) {
    init {
        require(exitEyeSpan in 0f..<enterEyeSpan && exitEyeSpan > 0 && enterEyeSpan <= 1)
        require(dwellMillis > 0 && maximumGapMillis in 1..dwellMillis && minimumFrames >= 2)
        require(enterDepthMeters.isFinite() && exitDepthMeters.isFinite())
        require(enterDepthMeters > 0 && exitDepthMeters > enterDepthMeters)
    }
}

internal class TheftRiskPolicy(private val settings: ProximitySettings) {
    private var previous: FaceDetection? = null
    private var started = 0L
    private var lastFrame = -1L
    private var frames = 0
    private var consecutiveNonMatches = 0
    private var firstNonMatchAt = 0L
    private var ownerOnTrack = false
    var observation = FaceObservation.CHECKING_PROXIMITY
        private set

    fun evaluate(
        faces: List<FaceDetection>,
        width: Int,
        height: Int,
        time: Long,
        depthMeters: ((FaceDetection) -> Float?)?,
        verify: (FaceDetection) -> FaceResult,
    ): FaceResult {
        require(time >= 0 && time > lastFrame) { "Frame timestamps must increase" }
        val interrupted = lastFrame >= 0 && time - lastFrame > settings.maximumGapMillis
        observation = if (interrupted) FaceObservation.PROXIMITY_INTERRUPTED else FaceObservation.CHECKING_PROXIMITY
        if (interrupted) resetTrack()
        lastFrame = time
        val candidates = faces.filter { face ->
            val center = face.box
            val tracked = previous?.box?.overlap(center)?.let { it >= 0.35f } == true
            val eyeThreshold = if (tracked) settings.exitEyeSpan else settings.enterEyeSpan
            val depthThreshold = if (tracked) settings.exitDepthMeters else settings.enterDepthMeters
            val depth = depthMeters?.invoke(face)
            val close = when {
                depthMeters == null -> face.eyeSpan / min(width, height) >= eyeThreshold
                depth == null || !depth.isFinite() || depth <= 0f -> false
                else -> depth <= depthThreshold
            }
            close && center.centerX / width in 0.20f..0.80f &&
                center.centerY / height in 0.15f..0.85f
        }
        if (candidates.size != 1) {
            resetTrack()
            return when {
                candidates.size > 1 -> FaceResult.AMBIGUOUS
                depthMeters != null && faces.isNotEmpty() -> FaceResult.INSUFFICIENT_EVIDENCE
                else -> FaceResult.NO_CANDIDATE
            }
        }
        val face = candidates.single()
        if (previous?.box?.overlap(face.box)?.let { it >= 0.35f } != true) {
            resetTrack()
            started = time
        }
        previous = face
        frames++
        if (time - started < settings.dwellMillis || frames < settings.minimumFrames) {
            return FaceResult.OBSERVING
        }
        val result = verify(face)
        if (result == FaceResult.OWNER) ownerOnTrack = true
        if (ownerOnTrack && (result == FaceResult.NON_MATCH || result == FaceResult.INSUFFICIENT_EVIDENCE)) {
            consecutiveNonMatches = 0
            return FaceResult.OWNER_TRACKED
        }
        if (result != FaceResult.NON_MATCH) {
            consecutiveNonMatches = 0
            return result
        }
        if (consecutiveNonMatches == 0) firstNonMatchAt = time
        consecutiveNonMatches++
        if (consecutiveNonMatches >= 3 && time - firstNonMatchAt >= 1200) {
            return FaceResult.RECHECK_REQUIRED
        }
        observation = FaceObservation.CONFIRMING_NON_MATCH
        return FaceResult.OBSERVING
    }

    private fun resetTrack() {
        previous = null
        ownerOnTrack = false
        frames = 0
        consecutiveNonMatches = 0
    }
}
