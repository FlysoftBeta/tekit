package io.tekit.face.demo

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import io.tekit.face.EnrollmentProgress
import io.tekit.face.EnrollmentPose
import io.tekit.face.EnrollmentStep
import io.tekit.face.FaceBackend
import io.tekit.face.FaceEngine
import io.tekit.face.FaceObservation
import io.tekit.face.FacePurpose
import io.tekit.face.FaceResult
import io.tekit.face.FaceSettings
import io.tekit.face.LowAngleProgress
import io.tekit.face.LowAngleStep
import io.tekit.face.VerificationMetrics
import java.io.File
import java.util.concurrent.Executors

class FaceActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var cameraPreview: Preview
    private lateinit var analyzer: ImageAnalysis
    private lateinit var sampleButton: Button
    private lateinit var lowAngleButton: Button
    private var engine: FaceEngine? = null
    private var backend = FaceBackend.CPU
    private var poseAwareMatching = false
    private var session: FaceEngine.Session? = null
    private var activePurpose: FacePurpose? = null
    private var lastCapture = -1L
    private var lastDiagnosticAt = -1L
    private var lastDiagnosticState: String? = null
    private var samplePose = -1
    private var poseSamples = 0
    private val sampleLabels = listOf("FRONT_CENTER", "FRONT_LOW", "SIDE_CENTER", "SIDE_FROM_BELOW")
    private val debugDiagnostics get() = applicationInfo.flags and
        android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) bindCamera() else report("Camera permission is required")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        status = TextView(this).apply {
            text = "Select a session"
            gravity = Gravity.CENTER
            setPadding(12, 16, 12, 16)
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(CheckBox(this@FaceActivity).apply {
                text = "Prefer NNAPI acceleration"
                setOnCheckedChangeListener { _, enabled ->
                    reconfigureInference { backend = if (enabled) FaceBackend.NNAPI else FaceBackend.CPU }
                }
            })
            if (debugDiagnostics) {
                addView(CheckBox(this@FaceActivity).apply {
                    text = "Try pose-aware matching"
                    setOnCheckedChangeListener { _, enabled ->
                        reconfigureInference { poseAwareMatching = enabled }
                    }
                })
            }
            lowAngleButton = action("Add low angle") { start(FacePurpose.LOW_ANGLE_ENROLLMENT) }
            addView(row(action("Enroll owner") { start(FacePurpose.ENROLLMENT) },
                lowAngleButton,
                action("Verify unlock") { start(FacePurpose.UNLOCK) }))
            addView(row(action("Check theft risk") { start(FacePurpose.THEFT_RISK) },
                action("Stop") { stopSession() }, action("Clear owner") { confirmClear() }))
            if (debugDiagnostics) {
                sampleButton = action("Sample metrics") { nextSamplePose() }
                addView(row(sampleButton, action("Sample low angle") { nextSamplePose(lowAngleOnly = true) }))
            }
        }
        setContentView(controls)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            bindCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun row(vararg buttons: Button) = LinearLayout(this).apply {
        buttons.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
    }

    private fun action(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun reconfigureInference(update: () -> Unit) {
        worker.execute {
            finishSampling()
            session = null
            engine?.close()
            engine = null
            update()
            runOnUiThread { updateLowAngleButton(null) }
            report("Inference settings changed. Select a session.")
        }
    }

    private fun start(purpose: FacePurpose) {
        if (!::analyzer.isInitialized) {
            report("Front camera is unavailable")
            return
        }
        worker.execute {
            try {
                if (purpose == FacePurpose.LOW_ANGLE_ENROLLMENT && activePurpose == purpose && session != null) {
                    session?.beginLowAngleCapture()
                    return@execute
                }
                finishSampling()
                session = null
                engine?.stop()
                val activeEngine = getOrOpenEngine()
                val callerAuthorized = purpose == FacePurpose.LOW_ANGLE_ENROLLMENT && consumeLowAngleApproval()
                session = activeEngine.start(purpose, lowAngleAuthorizedByCaller = callerAuthorized)
                activePurpose = purpose
                runOnUiThread { updateLowAngleButton(null) }
                lastCapture = -1
                lastDiagnosticAt = -1
                lastDiagnosticState = null
                if (debugDiagnostics) {
                    Log.i("TekitFaceDemo",
                        "session=$purpose backend=$backend poseAware=$poseAwareMatching callerAuthorized=$callerAuthorized")
                }
                report(when (purpose) {
                    FacePurpose.ENROLLMENT -> "Look toward the camera for enrollment"
                    FacePurpose.LOW_ANGLE_ENROLLMENT -> "First look straight at the camera to verify the owner"
                    FacePurpose.UNLOCK -> "Look toward the camera to verify"
                    FacePurpose.THEFT_RISK -> "Checking for sustained close presence"
                })
            } catch (failure: Exception) {
                if (debugDiagnostics) Log.i("TekitFaceDemo", "startFailed=${failure.javaClass.simpleName}")
                report(failure.message ?: "Unable to start face session")
            }
        }
    }

    private fun consumeLowAngleApproval(): Boolean {
        if (!debugDiagnostics) return false
        val file = noBackupFilesDir.resolve("low-angle-approval")
        if (!file.isFile) return false
        val expiresAt = file.readText().trim().toLongOrNull()
        return file.delete() && expiresAt != null && expiresAt > System.currentTimeMillis() / 1000
    }

    private fun stopSession(message: String? = "Session stopped") {
        worker.execute {
            finishSampling()
            session = null
            engine?.stop()
            runOnUiThread { updateLowAngleButton(null) }
            message?.let(::report)
        }
    }

    private fun getOrOpenEngine(): FaceEngine = engine ?: FaceEngine(
        this, installModelAssets(),
        FaceSettings(ownerThreshold = 0.74f, nonMatchThreshold = 0.45f, liveThreshold = 0.85f,
            enrollmentSideThreshold = 0.62f, poseAwareMatching = poseAwareMatching),
        backend,
    ).also { engine = it }

    private fun nextSamplePose(lowAngleOnly: Boolean = false) {
        if (!::analyzer.isInitialized) {
            report("Front camera is unavailable")
            return
        }
        worker.execute {
            try {
                if (samplePose >= 0 && poseSamples < SAMPLES_PER_POSE) return@execute
                if (samplePose == sampleLabels.lastIndex && !lowAngleOnly) {
                    finishSampling()
                    report("Metric sampling complete")
                    return@execute
                }
                session = null
                val activeEngine = getOrOpenEngine()
                activeEngine.stop()
                activeEngine.clearSampleReference()
                samplePose = if (lowAngleOnly) sampleLabels.lastIndex else samplePose + 1
                poseSamples = 0
                lastCapture = -1
                val label = sampleLabels[samplePose]
                Log.i("TekitFaceSample", "begin=$label backend=$backend")
                runOnUiThread {
                    preview.alpha = 0f
                    sampleButton.isEnabled = false
                }
                report("Sampling $label · 0/$SAMPLES_PER_POSE")
            } catch (failure: Exception) {
                finishSampling()
                report(failure.message ?: "Unable to start metric sampling")
            }
        }
    }

    private fun finishSampling() {
        if (samplePose < 0) return
        samplePose = -1
        poseSamples = 0
        engine?.clearSampleReference()
        runOnUiThread {
            preview.alpha = 1f
            sampleButton.text = "Sample metrics"
            sampleButton.isEnabled = true
        }
    }

    private fun recordSample(bitmap: Bitmap, gap: Long, started: Long) {
        val metrics = checkNotNull(engine).sampleMetrics(bitmap)
        val label = sampleLabels[samplePose]
        poseSamples++
        Log.i("TekitFaceSample", "pose=$label n=$poseSamples frameGapMs=$gap " +
            "processingMs=${SystemClock.elapsedRealtime() - started} $metrics")
        if (poseSamples == SAMPLES_PER_POSE) {
            engine?.clearSampleReference()
            val next = sampleLabels.getOrNull(samplePose + 1)
            report(if (next == null) "Samples complete" else "Position for $next, then tap to sample")
            runOnUiThread {
                sampleButton.text = if (next == null) "Finish sampling" else "Sample $next"
                sampleButton.isEnabled = true
            }
        } else {
            report("Sampling $label · $poseSamples/$SAMPLES_PER_POSE")
        }
    }

    private fun confirmClear() {
        android.app.AlertDialog.Builder(this)
            .setMessage("Delete the enrolled owner from this demo?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                worker.execute {
                    try {
                        finishSampling()
                        session = null
                        if (engine == null) {
                            report("Start a session before clearing enrollment")
                        } else {
                            engine?.clearOwner()
                            report("Owner enrollment cleared")
                        }
                    } catch (failure: Exception) {
                        report(failure.message ?: "Unable to clear enrollment")
                    }
                }
            }
            .show()
    }

    private fun installModelAssets(): File {
        val directory = File(cacheDir, "face-models-v1").apply { mkdirs() }
        for (name in listOf("face_detector.onnx", "face_recognizer.onnx", "minifasnet.onnx")) {
            try {
                assets.open(name).use { input ->
                    directory.resolve(name).outputStream().use { output -> input.copyTo(output) }
                }
            } catch (_: java.io.FileNotFoundException) {
                error("Run prepare_models.py and rebuild the demo to install the model assets")
            }
        }
        return directory
    }

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed || isFinishing) return@addListener
            try {
                val rotation = preview.display?.rotation ?: Surface.ROTATION_0
                val provider = future.get()
                val viewfinder = Preview.Builder().setTargetRotation(rotation).build()
                viewfinder.surfaceProvider = preview.surfaceProvider
                val analysis = ImageAnalysis.Builder()
                    .setTargetRotation(rotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, viewfinder, analysis)
                analysis.setAnalyzer(worker, ::analyze)
                cameraPreview = viewfinder
                analyzer = analysis
            } catch (failure: Exception) {
                report(failure.message ?: "Front camera unavailable")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        try {
            val active = session
            val sampling = samplePose >= 0 && poseSamples < SAMPLES_PER_POSE
            if (active == null && !sampling) return
            val timestamp = image.imageInfo.timestamp / 1_000_000
            if (timestamp <= lastCapture) return
            val gap = if (lastCapture >= 0) timestamp - lastCapture else 0
            lastCapture = timestamp
            val started = SystemClock.elapsedRealtime()
            val source = image.toBitmap()
            try {
                val upright = if (image.imageInfo.rotationDegrees == 0) source else {
                    val transform = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                    Bitmap.createBitmap(source, 0, 0, source.width, source.height, transform, true)
                }
                try {
                    if (sampling) {
                        recordSample(upright, gap, started)
                        return
                    }
                    checkNotNull(active)
                    val result = active.process(upright, timestamp)
                    val enrollment = active.enrollmentProgress
                    val lowAngle = active.lowAngleProgress
                    val observation = active.observation
                    report(lowAngle?.displayText(result) ?: enrollment?.displayText() ?: result.displayText(observation))
                    if (lowAngle != null) runOnUiThread { updateLowAngleButton(lowAngle.step) }
                    logFrame(result, enrollment, lowAngle, active.lowAnglePose, active.verificationMetrics,
                        observation, gap, started)
                    if ((result == FaceResult.OWNER && activePurpose == FacePurpose.UNLOCK) ||
                        result == FaceResult.ENROLLED || result == FaceResult.TIMED_OUT
                    ) {
                        session = null
                        engine?.stop()
                    }
                } finally {
                    if (upright !== source) upright.recycle()
                }
            } finally {
                source.recycle()
            }
        } catch (failure: Exception) {
            finishSampling()
            session = null
            engine?.stop()
            runOnUiThread { updateLowAngleButton(null) }
            if (debugDiagnostics) Log.i("TekitFaceDemo", "frameFailed=${failure.javaClass.simpleName}")
            report(failure.message ?: "Face session failed")
        } finally {
            image.close()
        }
    }

    private fun logFrame(
        result: FaceResult,
        enrollment: EnrollmentProgress?,
        lowAngle: LowAngleProgress?,
        lowAnglePose: Pair<Float, Float>?,
        verification: VerificationMetrics?,
        observation: FaceObservation,
        gap: Long,
        started: Long,
    ) {
        if (!debugDiagnostics) return
        val now = SystemClock.elapsedRealtime()
        val state = when {
            lowAngle != null -> "$result lowAngle=${lowAngle.step} samples=${lowAngle.accepted} " +
                "consistent=${lowAngle.consistent}"
            enrollment != null -> "$result step=${enrollment.step} pose=${enrollment.pose} samples=${enrollment.accepted}"
            result == FaceResult.OBSERVING -> "$result phase=$observation"
            else -> result.toString()
        }
        if (state != lastDiagnosticState || now - lastDiagnosticAt >= 1000) {
            val scores = verification?.let {
                " ownerScore=${it.ownerScore} lowAngleScore=${it.lowAngleScore} liveScore=${it.liveScore}"
            }.orEmpty()
            val pose = lowAnglePose?.let { " yawHint=${it.first} pitchHint=${it.second}" }.orEmpty()
            Log.i("TekitFaceDemo", "state=$state frameGapMs=$gap processingMs=${now - started}$scores$pose")
            lastDiagnosticAt = now
            lastDiagnosticState = state
        }
    }

    private fun updateLowAngleButton(step: LowAngleStep?) {
        lowAngleButton.text = when (step) {
            LowAngleStep.MOVE_TO_LOW_ANGLE -> "Capture this angle"
            LowAngleStep.COLLECTING -> "Capturing low angle"
            else -> "Add low angle"
        }
        lowAngleButton.isEnabled = step != LowAngleStep.VERIFY_OWNER && step != LowAngleStep.COLLECTING
    }

    private fun LowAngleProgress.displayText(result: FaceResult): String {
        if (result == FaceResult.AMBIGUOUS) return "Keep only one face in view, then verify again"
        if (result == FaceResult.PRESENTATION_REJECTED) return "Liveness check failed. Face the camera to verify again"
        return when (step) {
            LowAngleStep.VERIFY_OWNER -> "Look straight at the camera to verify the owner"
            LowAngleStep.MOVE_TO_LOW_ANGLE -> "Owner verified. Move to the failing angle and tap Capture this angle"
            LowAngleStep.COLLECTING -> {
                val count = "Low-angle samples $accepted/$minimumFrames"
                if (result == FaceResult.INSUFFICIENT_EVIDENCE) "$count · keep your whole face in even light"
                else if (accepted >= minimumFrames) "$count · collecting more consistent views ($consistent accepted)"
                else "$count · keep this angle in view"
            }
            LowAngleStep.COMPLETE -> "Saved $consistent low-angle templates alongside the original enrollment"
        }
    }

    private fun EnrollmentProgress.displayText(): String {
        fun direction(front: String) = when (pose) {
            EnrollmentPose.FRONT -> front
            EnrollmentPose.LEFT -> "Turn slightly to your left"
            EnrollmentPose.RIGHT -> "Turn slightly to your right"
        }
        val hint = when (step) {
            EnrollmentStep.WAITING_FOR_FACE -> "Center your face in the camera"
            EnrollmentStep.MULTIPLE_FACES -> "Keep only one face in view"
            EnrollmentStep.LOW_QUALITY -> "Keep your whole face in view and use even light"
            EnrollmentStep.PRESENTATION_REJECTED -> "Liveness check failed. Look straight at the camera"
            EnrollmentStep.SAMPLE_NOT_MATCHED -> "Sample skipped. " + direction("Look straight at the camera")
            EnrollmentStep.FOLLOW_GUIDE, EnrollmentStep.SAMPLE_ACCEPTED ->
                direction(if (reconnecting) "Look straight at the camera to continue" else "Look straight at the camera")
            EnrollmentStep.COMPLETE -> return "Owner enrolled ($accepted/$required samples)"
        }
        val detail = if (timedOut) "\nLast restart: sample timeout" else ""
        return "Enrollment $accepted/$required · $hint$detail"
    }

    private fun FaceResult.displayText(observation: FaceObservation) = when (this) {
        FaceResult.NO_CANDIDATE -> "Waiting for a face in range"
        FaceResult.OBSERVING -> when (observation) {
            FaceObservation.CONFIRMING_OWNER -> "Owner matched 1/2 · confirming"
            FaceObservation.CHECKING_PROXIMITY -> "Checking sustained close presence"
            FaceObservation.PROXIMITY_INTERRUPTED -> "Camera frames too far apart · restarting proximity check"
            FaceObservation.CONFIRMING_NON_MATCH -> "Owner not verified · checking again"
        }
        FaceResult.TIMED_OUT -> "Unlock timed out · select Verify unlock to retry"
        FaceResult.AMBIGUOUS -> "More than one face qualifies"
        FaceResult.INSUFFICIENT_EVIDENCE -> "Could not verify from this frame"
        FaceResult.OWNER -> "Owner verified"
        FaceResult.OWNER_TRACKED -> "Following the verified owner track"
        FaceResult.NON_MATCH -> "Face does not match the owner"
        FaceResult.PRESENTATION_REJECTED -> "Presentation check failed"
        FaceResult.RECHECK_REQUIRED -> "Owner re-check needed · look straight at the camera"
        FaceResult.ENROLLING -> "Capturing enrollment samples"
        FaceResult.ENROLLED -> "Owner enrolled"
    }

    private fun report(message: String) = runOnUiThread {
        if (!isDestroyed && status.text != message) status.text = message
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::analyzer.isInitialized) {
            val rotation = preview.display?.rotation ?: Surface.ROTATION_0
            analyzer.targetRotation = rotation
            cameraPreview.targetRotation = rotation
            stopSession("Orientation changed. Start a new session.")
        }
    }

    override fun onStop() {
        stopSession()
        super.onStop()
    }

    override fun onDestroy() {
        if (::analyzer.isInitialized) analyzer.clearAnalyzer()
        worker.execute { engine?.close() }
        worker.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val SAMPLES_PER_POSE = 6
    }
}
