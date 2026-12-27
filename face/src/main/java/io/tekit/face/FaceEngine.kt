package io.tekit.face

import android.content.Context
import android.graphics.Bitmap
import java.io.File

enum class FacePurpose { ENROLLMENT, LOW_ANGLE_ENROLLMENT, UNLOCK, THEFT_RISK }

data class VerificationMetrics(val ownerScore: Float?, val lowAngleScore: Float?, val liveScore: Float)

/** Thresholds are calibrated against the exact model artifacts and camera. */
data class FaceSettings(
    val ownerThreshold: Float,
    val nonMatchThreshold: Float,
    val liveThreshold: Float,
    val proximity: ProximitySettings = ProximitySettings(),
    val enrollmentSideThreshold: Float = ownerThreshold,
    val theftNonMatchThreshold: Float = minOf(nonMatchThreshold, 0.30f),
    val poseAwareMatching: Boolean = false,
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
    private val lowAngleStore = OwnerTemplates(context, lowAngle = true)
    private var lowAngleTemplates = if (templates.isEmpty()) emptyList() else lowAngleStore.load(store.binding())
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
            val ownerScore = embedding?.let { PoseMatcher.maximum(it, templates) }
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
    fun start(purpose: FacePurpose, lowAngleAuthorizedByCaller: Boolean = false): Session {
        check(!closed)
        check(purpose == FacePurpose.ENROLLMENT || hasOwner) { "Enroll the owner first" }
        require(!lowAngleAuthorizedByCaller || purpose == FacePurpose.LOW_ANGLE_ENROLLMENT)
        invalidateSession()
        return Session(purpose, lowAngleAuthorizedByCaller).also { session = it }
    }

    @Synchronized
    fun clearOwner() {
        check(!closed)
        invalidateSession()
        store.clear()
        lowAngleStore.clear()
        templates.forEach { it.embedding.fill(0f) }
        lowAngleTemplates.forEach { it.embedding.fill(0f) }
        templates = emptyList()
        lowAngleTemplates = emptyList()
    }

    @Synchronized
    fun stop() = invalidateSession()

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        invalidateSession()
        clearSampleReference()
        templates.forEach { it.embedding.fill(0f) }
        lowAngleTemplates.forEach { it.embedding.fill(0f) }
        templates = emptyList()
        lowAngleTemplates = emptyList()
        models.close()
    }

    private fun invalidateSession() {
        session?.discardEnrollment()
        session = null
    }

    inner class Session internal constructor(
        private val purpose: FacePurpose,
        private val lowAngleAuthorizedByCaller: Boolean,
    ) {
        private val riskPolicy = TheftRiskPolicy(settings.proximity)
        private val unlockPolicy = UnlockPolicy()
        private val enrollment = if (purpose == FacePurpose.ENROLLMENT) {
            EnrollmentSamples(settings.ownerThreshold, settings.enrollmentSideThreshold)
        } else {
            null
        }
        private val lowAngle = if (purpose == FacePurpose.LOW_ANGLE_ENROLLMENT) {
            LowAngleEnrollment(settings.ownerThreshold)
        } else {
            null
        }
        private var lastFrame = -1L
        private var consecutiveRiskGaps = 0
        private var terminal: FaceResult? = null
        private var completedLowAngleProgress: LowAngleProgress? = null

        val observation: FaceObservation
            get() = synchronized(this@FaceEngine) {
                if (purpose == FacePurpose.THEFT_RISK) riskPolicy.observation else FaceObservation.CONFIRMING_OWNER
            }

        val enrollmentProgress: EnrollmentProgress?
            get() = synchronized(this@FaceEngine) { enrollment?.progress }

        val lowAngleProgress: LowAngleProgress?
            get() = synchronized(this@FaceEngine) { completedLowAngleProgress ?: lowAngle?.progress }

        fun beginLowAngleCapture() = synchronized(this@FaceEngine) {
            if (session === this) lowAngle?.beginCapture()
        }

        var lowAnglePose: Pair<Float, Float>? = null
            private set

        var verificationMetrics: VerificationMetrics? = null
            private set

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
            verificationMetrics = null
            lowAnglePose = null
            val frame = RgbFrame(bitmap)
            val acceptsLowAngleDetection = lowAngle?.authorized == true ||
                (purpose == FacePurpose.UNLOCK && lowAngleTemplates.isNotEmpty())
            val faces = if (acceptsLowAngleDetection) {
                models.detect(frame, minimumConfidence = 0.85f).filter {
                    it.confidence >= 0.9f || it.supportsSupplementalCrop()
                }
            } else {
                models.detect(frame)
            }
            if (lowAngle != null) return@synchronized enrollLowAngle(lowAngle, frame, faces, timestampMillis)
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

        private fun verify(
            frame: RgbFrame,
            face: FaceDetection,
            theftRisk: Boolean = false,
            allowSupplemental: Boolean = true,
        ): FaceResult {
            val strict = if (face.confidence >= 0.9f) models.alignedCrop(frame, face) else null
            val useLowAngle = allowSupplemental && face.supportsSupplementalCrop() && lowAngleTemplates.isNotEmpty()
            val crop = strict ?: if (useLowAngle) models.alignedCrop(frame, face, lowAngle = true) else null
            if (crop == null) return FaceResult.INSUFFICIENT_EVIDENCE
            val live = models.liveProbability(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            verificationMetrics = VerificationMetrics(null, null, live)
            if (live < settings.liveThreshold) return FaceResult.PRESENTATION_REJECTED
            val embedding = models.embed(crop) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            val scores = try {
                val pose = face.pose()
                fun match(bank: List<FaceTemplate>): Float? =
                    if (settings.poseAwareMatching && allowSupplemental && !theftRisk) {
                        PoseMatcher.sideAugmented(embedding, pose, bank)
                    } else {
                        PoseMatcher.maximum(embedding, bank)
                    }
                VerificationMetrics(
                    strict?.let { match(templates) },
                    if (useLowAngle) match(lowAngleTemplates) else null,
                    live,
                )
            } finally {
                embedding.fill(0f)
            }
            verificationMetrics = scores
            val score = maxOf(scores.ownerScore ?: -1f, scores.lowAngleScore ?: -1f)
            return when {
                score >= settings.ownerThreshold -> FaceResult.OWNER
                strict != null && theftRisk && score < settings.theftNonMatchThreshold && face.suitableForNonMatch() ->
                    FaceResult.NON_MATCH
                strict != null && !theftRisk && score < settings.nonMatchThreshold -> FaceResult.NON_MATCH
                else -> FaceResult.INSUFFICIENT_EVIDENCE
            }
        }

        private fun enrollLowAngle(
            samples: LowAngleEnrollment, frame: RgbFrame, faces: List<FaceDetection>, time: Long,
        ): FaceResult {
            if (faces.size != 1) {
                samples.reset()
                return if (faces.isEmpty()) FaceResult.NO_CANDIDATE else FaceResult.AMBIGUOUS
            }
            val face = faces.single()
            lowAnglePose = face.yawHint() to face.pitchHint()
            samples.observe(face.box, time)
            if (!samples.authorized) {
                val result = verify(frame, face, allowSupplemental = false)
                val live = verificationMetrics?.liveScore
                val authorized = result == FaceResult.OWNER || (lowAngleAuthorizedByCaller &&
                    live != null && live >= settings.liveThreshold && face.suitableForNonMatch())
                samples.confirmOwner(if (authorized) FaceResult.OWNER else result, time)
                return if (authorized) FaceResult.ENROLLING else result
            }
            if (!samples.capturing || !samples.ready(time)) return FaceResult.ENROLLING
            if (!face.supportsSupplementalCrop()) return FaceResult.INSUFFICIENT_EVIDENCE
            val crop = models.alignedCrop(frame, face, lowAngle = true) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            val live = models.liveProbability(frame, face) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            verificationMetrics = VerificationMetrics(null, null, live)
            if (live < settings.liveThreshold) {
                samples.reset()
                return FaceResult.PRESENTATION_REJECTED
            }
            val embedding = models.embed(crop) ?: return FaceResult.INSUFFICIENT_EVIDENCE
            if (!samples.offer(embedding, time, face.pose())) return FaceResult.ENROLLING
            val newTemplates = samples.completedTemplates()
            try {
                lowAngleStore.save(newTemplates, store.binding())
            } catch (failure: Exception) {
                samples.reset()
                throw failure
            }
            lowAngleTemplates.forEach { it.embedding.fill(0f) }
            lowAngleTemplates = newTemplates
            completedLowAngleProgress = samples.progress
            samples.releaseTemplates()
            terminal = FaceResult.ENROLLED
            return FaceResult.ENROLLED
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
            when (samples.offer(embedding, time, face.pose())) {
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
            templates.forEach { it.embedding.fill(0f) }
            templates = newTemplates
            lowAngleTemplates.forEach { it.embedding.fill(0f) }
            lowAngleTemplates = emptyList()
            samples.releaseTemplates()
            terminal = FaceResult.ENROLLED
            return FaceResult.ENROLLED
        }

        internal fun discardEnrollment() {
            enrollment?.discard()
            lowAngle?.reset()
        }
    }
}
