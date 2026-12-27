package io.tekit.face

internal data class FacePose(val yaw: Float, val pitch: Float) {
    fun distanceTo(other: FacePose): Float =
        kotlin.math.hypot(yaw - other.yaw, pitch - other.pitch)
}

internal fun FaceDetection.pose(): FacePose? {
    val yaw = yawHint()
    val pitch = pitchHint()
    return if (yaw.isFinite() && pitch.isFinite()) FacePose(yaw, pitch) else null
}

internal data class FaceTemplate(val embedding: FloatArray, val pose: FacePose? = null)

/** A fallback keeps existing templates usable when they have no pose metadata or coverage. */
internal object PoseMatcher {
    fun maximum(probe: FloatArray, templates: List<FaceTemplate>): Float? =
        templates.maxOfOrNull { similarity(probe, it.embedding) }

    fun neighbors(probe: FloatArray, pose: FacePose?, templates: List<FaceTemplate>): Float? =
        maximum(probe, shortlist(pose, templates) ?: templates)

    fun sideAugmented(probe: FloatArray, pose: FacePose?, templates: List<FaceTemplate>): Float? {
        val baseline = maximum(probe, templates) ?: return null
        if (pose == null || kotlin.math.abs(pose.yaw) < 0.15f || pose.pitch < 0.30f) return baseline
        return maxOf(baseline, prototype(probe, pose, templates) ?: baseline)
    }

    fun prototype(probe: FloatArray, pose: FacePose?, templates: List<FaceTemplate>): Float? {
        val nearby = shortlist(pose, templates) ?: return maximum(probe, templates)
        val individual = maximum(probe, nearby) ?: return null
        val nearest = nearby.first().embedding
        val corroborating = nearby.drop(1).filter { similarity(nearest, it.embedding) >= 0.74f }
        if (corroborating.isEmpty()) return individual
        val mean = nearest.copyOf()
        for (template in corroborating) {
            for (index in mean.indices) mean[index] += template.embedding[index]
        }
        val normalized = unitEmbedding(mean)
        mean.fill(0f)
        if (normalized == null) return individual
        return maxOf(individual, similarity(probe, normalized)).also { normalized.fill(0f) }
    }

    private fun shortlist(pose: FacePose?, templates: List<FaceTemplate>): List<FaceTemplate>? {
        if (pose == null || templates.any { it.pose == null }) return null
        val nearby = templates.map { it to pose.distanceTo(checkNotNull(it.pose)) }
            .filter { (_, distance) -> distance <= 0.22f }
            .sortedBy { (_, distance) -> distance }
            .take(3)
        return if (nearby.size >= 2) nearby.map { (template, _) -> template } else null
    }
}
