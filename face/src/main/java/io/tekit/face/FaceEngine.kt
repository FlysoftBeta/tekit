package io.tekit.face

import android.content.Context
import android.graphics.Bitmap
import java.io.File

enum class FacePurpose { ENROLLMENT, UNLOCK, THEFT_RISK }

/** Thresholds are calibrated against the exact model artifacts and camera. */
data class FaceSettings(
    val ownerThreshold: Float,
    val nonMatchThreshold: Float,
    val liveThreshold: Float,
    val proximity: ProximitySettings = ProximitySettings(),
) {
    init {
        require(ownerThreshold in 0f..1f && nonMatchThreshold in 0f..<ownerThreshold)
        require(liveThreshold in 0.5f..1f)
    }
}

/** One engine per app process. Call inference on a worker thread. */
class FaceEngine(
    context: Context,
    modelDirectory: File,
    private val settings: FaceSettings,
    backend: FaceBackend = FaceBackend.CPU,
) : AutoCloseable {
    private val store = OwnerTemplates(context)
    private var templates = store.load()
    private val models = FaceModels(modelDirectory, backend)
    private var session: Session? = null
    private var closed = false

    @get:Synchronized
    val hasOwner: Boolean get() = templates.isNotEmpty()

    /** The caller authorizes enrollment and acts on verification results. */
    @Synchronized
    fun start(purpose: FacePurpose): Session {
        check(!closed)
        check(purpose == FacePurpose.ENROLLMENT || hasOwner) { "Enroll the owner first" }
        invalidateSession()
        return Session(purpose).also { session = it }
    }

    @Synchronized
    fun clearOwner() {
        check(!closed)
        invalidateSession()
        store.clear()
        templates.forEach { it.fill(0f) }
        templates = emptyList()
    }

    @Synchronized
    fun stop() = invalidateSession()

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        invalidateSession()
        templates.forEach { it.fill(0f) }
        templates = emptyList()
        models.close()
    }

    private fun invalidateSession() {
        session?.discardEnrollment()
        session = null
    }

    inner class Session internal constructor(private val purpose: FacePurpose) {
        private val riskPolicy = TheftRiskPolicy(settings.proximity)
        private val samples = mutableListOf<FloatArray>()
        private var previous: FaceDetection? = null
        private var lastFrame = -1L
        private var lastSample = -1L
        private var consecutiveMatches = 0
        private var terminal: FaceResult? = null

        /**
         * Supply upright, unmirrored pixels and a monotonic capture timestamp.
         * An optional depth provider returns synchronized distance in meters per detection.
         */
        fun process(
            bitmap: Bitmap,
            timestampMillis: Long,
            depthMeters: ((FaceDetection) -> Float?)? = null,
        ): FaceResult = synchronized(this@FaceEngine) {
            check(session === this) { "Session is no longer active" }
            terminal?.let { return@synchronized it }
            require(timestampMillis >= 0 && timestampMillis > lastFrame)
            if (lastFrame >= 0 && timestampMillis - lastFrame > 1000) resetTrack()
            lastFrame = timestampMillis
            val frame = RgbFrame(bitmap)
            val faces = models.detect(frame)
            if (purpose == FacePurpose.THEFT_RISK) {
                val result = riskPolicy.evaluate(faces, frame.width, frame.height, timestampMillis, depthMeters) {
                    verify(frame, it)
                }
                if (result == FaceResult.RISK_CONFIRMED) terminal = result
                return@synchronized result
            }
            if (faces.size != 1) {
                resetTrack()
                return@synchronized if (faces.isEmpty()) FaceResult.NO_CANDIDATE else FaceResult.AMBIGUOUS
            }
            val face = faces.single()
            if (previous?.box?.overlap(face.box)?.let { it >= 0.35f } != true) resetTrack()
            previous = face
            if (purpose == FacePurpose.ENROLLMENT) return@synchronized enroll(frame, face, timestampMillis)

            val result = verify(frame, face)
            consecutiveMatches = if (result == FaceResult.OWNER) consecutiveMatches + 1 else 0
            if (consecutiveMatches >= 2) terminal = FaceResult.OWNER
            if (result == FaceResult.OWNER && terminal == null) FaceResult.OBSERVING else result
        }

        private fun verify(frame: RgbFrame, face: FaceDetection): FaceResult {
            val crop = models.alignedCrop(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            val live = models.liveProbability(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            if (live < settings.liveThreshold) return FaceResult.PRESENTATION_REJECTED
            val embedding = models.embed(crop) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            val score = templates.maxOf { similarity(embedding, it) }
            embedding.fill(0f)
            return when {
                score >= settings.ownerThreshold -> FaceResult.OWNER
                score < settings.nonMatchThreshold -> FaceResult.NON_MATCH
                else -> FaceResult.INSUFFICIENT_EVIDENCE
            }
        }

        private fun enroll(frame: RgbFrame, face: FaceDetection, time: Long): FaceResult {
            if (lastSample >= 0 && time - lastSample < 250) return FaceResult.ENROLLING
            val crop = models.alignedCrop(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            val live = models.liveProbability(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            if (live < settings.liveThreshold) {
                discardEnrollment()
                return FaceResult.PRESENTATION_REJECTED
            }
            val embedding = models.embed(crop) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            if (samples.firstOrNull()?.let { similarity(embedding, it) < settings.ownerThreshold } == true) {
                discardEnrollment()
                embedding.fill(0f)
                return FaceResult.INSUFFICIENT_EVIDENCE
            }
            if (samples.size < OwnerTemplates.SAMPLE_COUNT - 1) {
                samples += embedding
                lastSample = time
                return FaceResult.ENROLLING
            }
            val newTemplates = samples + embedding
            try {
                store.save(newTemplates)
            } catch (failure: Exception) {
                embedding.fill(0f)
                throw failure
            }
            templates.forEach { it.fill(0f) }
            templates = newTemplates
            samples.clear()
            terminal = FaceResult.ENROLLED
            return FaceResult.ENROLLED
        }

        internal fun discardEnrollment() {
            samples.forEach { it.fill(0f) }
            samples.clear()
            lastSample = -1L
        }

        private fun resetTrack() {
            previous = null
            consecutiveMatches = 0
            discardEnrollment()
        }
    }
}
