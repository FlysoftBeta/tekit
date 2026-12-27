package io.tekit.face

/** Numeric and categorical diagnostics for one capture. Coordinates are normalized. */
data class FaceSample(
    val stage: String,
    val detections: Int,
    val detectorConfidence: Float? = null,
    val centerX: Float? = null,
    val centerY: Float? = null,
    val relativeEyeSpan: Float? = null,
    val yawHint: Float? = null,
    val pitchHint: Float? = null,
    val alignmentError: Float? = null,
    val luminance: Float? = null,
    val luminanceVariance: Float? = null,
    val liveScore: Float? = null,
    val ownerScore: Float? = null,
    val poseReferenceScore: Float? = null,
)

internal class CropDiagnostic {
    var failure: String? = null
    var alignmentError: Float? = null
    var luminance: Float? = null
    var luminanceVariance: Float? = null
}

/** Relative nose position perpendicular to the eye line. This is a pose proxy, in eye spans. */
internal fun FaceDetection.pitchHint(): Float {
    val (firstEye, secondEye, nose) = landmarks
    val dx = secondEye.x - firstEye.x
    val dy = secondEye.y - firstEye.y
    return ((nose.y - firstEye.y) * dx - (nose.x - firstEye.x) * dy) / (dx * dx + dy * dy)
}

/** Excludes upward views that can look straight ahead on the yaw axis alone. */
internal fun FaceDetection.suitableForNonMatch() =
    yawHint() in -0.12f..0.12f && pitchHint() >= 0.30f
