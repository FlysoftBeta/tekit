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
    val enrollmentSideThreshold: Float = ownerThreshold,
    val theftNonMatchThreshold: Float = minOf(nonMatchThreshold, 0.30f),
) {
    init {
        require(ownerThreshold in 0f..1f && nonMatchThreshold in 0f..<ownerThreshold)
        require(liveThreshold in 0.5f..1f)
        require(enrollmentSideThreshold in nonMatchThreshold..ownerThreshold)
        require(theftNonMatchThreshold in 0f..nonMatchThreshold)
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
    private var sampleReference: FloatArray? = null
    private var session: Session? = null
    private var closed = false

    @get:Synchronized
    val hasOwner: Boolean get() = templates.isNotEmpty()

    @Synchronized
    fun clearSampleReference() {
        sampleReference?.fill(0f)
        sampleReference = null
    }

    /** Evaluates a diagnostic frame without recording a template or affecting a session. */
    @Synchronized
    fun sampleMetrics(bitmap: Bitmap): FaceSample {
        check(!closed)
        val frame = RgbFrame(bitmap)
        val detections = models.detect(frame, minimumConfidence = 0.45f)
        val eligible = detections.filter { it.confidence >= 0.9f }
        if (eligible.size > 1) return FaceSample("MULTIPLE_FACES", eligible.size)
        val face = eligible.singleOrNull() ?: detections.firstOrNull()
            ?: return FaceSample("NO_DETECTION_ABOVE_0_45", 0)

        val diagnostic = CropDiagnostic()
        val crop = models.alignedCrop(frame, face, diagnostic)
        val live = if (crop != null) models.liveProbability(frame, face) else null
        val embedding = crop?.let(models::embed)
        val (score, poseReferenceScore) = try {
            val ownerScore = embedding?.let { sample -> templates.maxOfOrNull { similarity(sample, it) } }
            val referenceScore = embedding?.let { sample -> sampleReference?.let { similarity(sample, it) } }
            if (embedding != null && sampleReference == null && eligible.isNotEmpty() &&
                live != null && live >= settings.liveThreshold
            ) {
                sampleReference = embedding.copyOf()
            }
            ownerScore to referenceScore
        } finally {
            embedding?.fill(0f)
        }
        val stage = when {
            eligible.isEmpty() -> "DETECTOR_CONFIDENCE"
            diagnostic.failure != null -> checkNotNull(diagnostic.failure)
            crop == null -> "CROP_UNAVAILABLE"
            live == null -> "LIVENESS_UNAVAILABLE"
            live < settings.liveThreshold -> "LIVENESS_THRESHOLD"
            score == null -> "OWNER_SCORE_UNAVAILABLE"
            score < settings.ownerThreshold -> "OWNER_THRESHOLD"
            else -> "OWNER_MATCH"
        }
        return FaceSample(
            stage = stage,
            detections = eligible.size,
            detectorConfidence = face.confidence,
            centerX = face.box.centerX / frame.width,
            centerY = face.box.centerY / frame.height,
            relativeEyeSpan = face.eyeSpan / minOf(frame.width, frame.height),
            yawHint = face.yawHint().takeIf(Float::isFinite),
            pitchHint = face.pitchHint().takeIf(Float::isFinite),
            alignmentError = diagnostic.alignmentError,
            luminance = diagnostic.luminance,
            luminanceVariance = diagnostic.luminanceVariance,
            liveScore = live,
            ownerScore = score,
            poseReferenceScore = poseReferenceScore,
        )
    }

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
        clearSampleReference()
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
        private val unlockPolicy = UnlockPolicy()
        private val enrollment = if (purpose == FacePurpose.ENROLLMENT) {
            EnrollmentSamples(settings.ownerThreshold, settings.enrollmentSideThreshold)
        } else {
            null
        }
        private var lastFrame = -1L
        private var consecutiveRiskGaps = 0
        private var terminal: FaceResult? = null

        val observation: FaceObservation
            get() = synchronized(this@FaceEngine) {
                if (purpose == FacePurpose.THEFT_RISK) riskPolicy.observation else FaceObservation.CONFIRMING_OWNER
            }

        val enrollmentProgress: EnrollmentProgress?
            get() = synchronized(this@FaceEngine) { enrollment?.progress }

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
            if (purpose == FacePurpose.UNLOCK && unlockPolicy.timedOut(timestampMillis)) {
                terminal = FaceResult.TIMED_OUT
                return@synchronized FaceResult.TIMED_OUT
            }
            lastFrame = timestampMillis
            val frame = RgbFrame(bitmap)
            val faces = models.detect(frame)
            if (purpose == FacePurpose.THEFT_RISK) {
                val result = riskPolicy.evaluate(faces, frame.width, frame.height, timestampMillis, depthMeters) {
                    verify(frame, it, theftRisk = true)
                }
                consecutiveRiskGaps = if (result == FaceResult.OBSERVING &&
                    riskPolicy.observation == FaceObservation.PROXIMITY_INTERRUPTED
                ) consecutiveRiskGaps + 1 else 0
                if (consecutiveRiskGaps == 2) models.fallBackForFrameGaps()
                return@synchronized result
            }
            if (enrollment != null) return@synchronized enroll(enrollment, frame, faces, timestampMillis)
            val frameResult = when (faces.size) {
                0 -> FaceResult.NO_CANDIDATE
                1 -> verify(frame, faces.single())
                else -> FaceResult.AMBIGUOUS
            }
            val result = unlockPolicy.evaluate(frameResult, timestampMillis)
            if (result == FaceResult.OWNER) terminal = result
            result
        }

        private fun verify(frame: RgbFrame, face: FaceDetection, theftRisk: Boolean = false): FaceResult {
            val crop = models.alignedCrop(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            val live = models.liveProbability(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            if (live < settings.liveThreshold) return FaceResult.PRESENTATION_REJECTED
            val embedding = models.embed(crop) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            val score = templates.maxOf { similarity(embedding, it) }
            embedding.fill(0f)
            return when {
                score >= settings.ownerThreshold -> FaceResult.OWNER
                theftRisk && score < settings.theftNonMatchThreshold && face.suitableForNonMatch() -> FaceResult.NON_MATCH
                !theftRisk && score < settings.nonMatchThreshold -> FaceResult.NON_MATCH
                else -> FaceResult.INSUFFICIENT_EVIDENCE
            }
        }

        private fun enroll(
            samples: EnrollmentSamples,
            frame: RgbFrame,
            faces: List<FaceDetection>,
            time: Long,
        ): FaceResult {
            samples.expireIfIdle(time)
            if (faces.isEmpty()) {
                samples.interrupt(EnrollmentStep.WAITING_FOR_FACE)
                return FaceResult.NO_CANDIDATE
            }
            if (faces.size > 1) {
                samples.interrupt(EnrollmentStep.MULTIPLE_FACES)
                return FaceResult.AMBIGUOUS
            }
            val face = faces.single()
            samples.observe(face.box)
            if (!samples.readyForSample(time) || !samples.poseMatches(face.yawHint())) {
                samples.report(EnrollmentStep.FOLLOW_GUIDE)
                return FaceResult.ENROLLING
            }

            val crop = models.alignedCrop(frame, face)
            val live = if (crop != null) models.liveProbability(frame, face) else null
            if (crop == null || live == null) {
                samples.report(EnrollmentStep.LOW_QUALITY)
                return FaceResult.INSUFFICIENT_EVIDENCE
            }
            if (live < settings.liveThreshold) {
                samples.interrupt(EnrollmentStep.PRESENTATION_REJECTED)
                return FaceResult.PRESENTATION_REJECTED
            }
            val embedding = models.embed(crop)
            if (embedding == null) {
                samples.report(EnrollmentStep.LOW_QUALITY)
                return FaceResult.INSUFFICIENT_EVIDENCE
            }
            when (samples.offer(embedding, time)) {
                EnrollmentStep.SAMPLE_NOT_MATCHED -> return FaceResult.INSUFFICIENT_EVIDENCE
                EnrollmentStep.COMPLETE -> Unit
                else -> return FaceResult.ENROLLING
            }
            val newTemplates = samples.completedTemplates()
            try {
                store.save(newTemplates)
            } catch (failure: Exception) {
                samples.discard()
                throw failure
            }
            templates.forEach { it.fill(0f) }
            templates = newTemplates
            samples.releaseTemplates()
            terminal = FaceResult.ENROLLED
            return FaceResult.ENROLLED
        }

        internal fun discardEnrollment() {
            enrollment?.discard()
        }
    }
}
