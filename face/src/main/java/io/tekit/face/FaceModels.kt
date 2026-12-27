package io.tekit.face

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val DETECTOR_SIZE = 640
private const val CROP_SIZE = 112
private const val SPOOF_SIZE = 80

private data class Anchor(val x: Float, val y: Float, val size: Int)

internal class FaceModels(directory: File, requestedBackend: FaceBackend) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val backend = if (requestedBackend == FaceBackend.NNAPI &&
        Build.HARDWARE in setOf("ranchu", "goldfish")
    ) {
        // Android Emulator exposes sample NNAPI drivers, with native compilation failures.
        Log.i("TekitFace", "Android Emulator: using ONNX Runtime CPU for all face models")
        FaceBackend.CPU
    } else {
        requestedBackend
    }
    private val sessions = mutableListOf<OnnxFaceModel>()
    private val detector: OnnxFaceModel
    private val recognizer: OnnxFaceModel
    private val antiSpoof: OnnxFaceModel

    init {
        try {
            detector = load(directory, "face_detector")
            recognizer = load(directory, "face_recognizer")
            antiSpoof = load(directory, "minifasnet")
        } catch (failure: Exception) {
            closeSessions()
            throw failure
        }
    }

    private fun load(directory: File, name: String): OnnxFaceModel {
        val path = directory.resolve("$name.onnx")
        require(path.isFile) { "Missing model: $name.onnx" }
        return OnnxFaceModel(environment, path, backend).also(sessions::add)
    }

    fun detect(frame: RgbFrame, minimumConfidence: Float = 0.9f): List<FaceDetection> {
        val sx = frame.width.toFloat() / DETECTOR_SIZE
        val sy = frame.height.toFloat() / DETECTOR_SIZE
        val image = frame.tensor(DETECTOR_SIZE) { x, y ->
            Point(((x + 0.5f) * sx - 0.5f).coerceIn(0f, frame.width - 1f),
                ((y + 0.5f) * sy - 0.5f).coerceIn(0f, frame.height - 1f))
        }
        val candidates = tensor(image, DETECTOR_SIZE).use { input ->
            detector.run(mapOf("image" to input)).use { result ->
                decode(result.floats("bbox_regressions"), result.floats("classifications"),
                    result.floats("landmark_regressions"), sx, sy, minimumConfidence)
            }
        }
        val faces = mutableListOf<FaceDetection>()
        for (candidate in candidates.sortedByDescending { it.confidence }) {
            if (faces.none { it.box.overlap(candidate.box) > 0.4f }) faces += candidate
        }
        return faces
    }

    private fun decode(
        boxes: FloatBuffer, scores: FloatBuffer, landmarks: FloatBuffer, sx: Float, sy: Float,
        minimumConfidence: Float,
    ): List<FaceDetection> = buildList {
        for ((i, anchor) in anchors.withIndex()) {
            val confidence = scores[i * 2 + 1]
            if (!confidence.isFinite() || confidence < minimumConfidence) continue
            val offset = i * 4
            val x = anchor.x + boxes[offset] * 0.1f * anchor.size
            val y = anchor.y + boxes[offset + 1] * 0.1f * anchor.size
            val halfWidth = exp(boxes[offset + 2] * 0.2f) * anchor.size / 2
            val halfHeight = exp(boxes[offset + 3] * 0.2f) * anchor.size / 2
            val box = FaceBox((x - halfWidth) * sx, (y - halfHeight) * sy,
                (x + halfWidth) * sx, (y + halfHeight) * sy)
            val points = List(5) { point ->
                val index = i * 10 + point * 2
                Point((anchor.x + landmarks[index] * 0.1f * anchor.size) * sx,
                    (anchor.y + landmarks[index + 1] * 0.1f * anchor.size) * sy)
            }
            if (box.width.isFinite() && box.height.isFinite() && box.width > 0 && box.height > 0 &&
                points.all { it.x.isFinite() && it.y.isFinite() }) {
                add(FaceDetection(box, points, confidence))
            }
        }
    }

    fun alignedCrop(
        frame: RgbFrame,
        face: FaceDetection,
        diagnostic: CropDiagnostic? = null,
        lowAngle: Boolean = false,
        alignment: CropAlignment = CropAlignment.SIMILARITY,
    ): FloatArray? {
        val box = face.box
        val eyes = face.eyeSpan
        val landmarkOutside = face.landmarks.any {
            it.x < 0 || it.x >= frame.width || it.y < 0 || it.y >= frame.height
        }
        val failure = when {
            landmarkOutside -> "LANDMARK_OUTSIDE_FRAME"
            eyes < 24 -> "SMALL_EYE_SPAN"
            box.left < 0 || box.top < 0 || box.right >= frame.width || box.bottom >= frame.height -> "BOX_CLIPPED"
            else -> null
        }
        if (failure != null) {
            if (diagnostic == null) return null
            diagnostic.failure = failure
            if (landmarkOutside || eyes < 14) return null
        }

        val sourceCenter = Point(face.landmarks.map { it.x }.average().toFloat(),
            face.landmarks.map { it.y }.average().toFloat())
        var dot = 0f
        var cross = 0f
        var length = 0f
        for (index in reference.indices) {
            val dx = reference[index].x - referenceCenter.x
            val dy = reference[index].y - referenceCenter.y
            val x = face.landmarks[index].x - sourceCenter.x
            val y = face.landmarks[index].y - sourceCenter.y
            length += dx * dx + dy * dy
            dot += dx * x + dy * y
            cross += dx * y - dy * x
        }
        val a = dot / length
        val b = cross / length
        val eyeWarp = if (alignment == CropAlignment.SIMILARITY) null else {
            EyeAxisWarp.fit(reference, face.landmarks, alignment == CropAlignment.EYE_AXIS_SHEAR)
        }
        fun project(x: Float, y: Float): Point {
            if (eyeWarp != null) return eyeWarp.project(x, y)
            val dx = x - referenceCenter.x
            val dy = y - referenceCenter.y
            return Point(sourceCenter.x + a * dx - b * dy, sourceCenter.y + b * dx + a * dy)
        }
        val error = reference.indices.sumOf { index ->
            val point = project(reference[index].x, reference[index].y)
            val dx = point.x - face.landmarks[index].x
            val dy = point.y - face.landmarks[index].y
            (dx * dx + dy * dy).toDouble()
        }
        val normalizedError = (sqrt(error / 5) / eyes).toFloat()
        if (diagnostic != null) diagnostic.alignmentError = normalizedError
        val maxError = if (lowAngle) 0.25f else 0.20f
        if (normalizedError > maxError) {
            if (diagnostic == null) return null
            if (diagnostic.failure == null) diagnostic.failure = "ALIGNMENT_ERROR"
            if (normalizedError > 0.45f) return null
        }

        val crop = frame.tensor(CROP_SIZE) { x, y -> project(x.toFloat(), y.toFloat()) }
        var sum = 0.0
        var squares = 0.0
        var samples = 0
        val plane = CROP_SIZE * CROP_SIZE
        for (y in 36..88 step 2) {
            for (x in 31..81 step 2) {
                val index = y * CROP_SIZE + x
                val luminance = 0.299 * crop[index] + 0.587 * crop[index + plane] +
                    0.114 * crop[index + 2 * plane]
                sum += luminance
                squares += luminance * luminance
                samples++
            }
        }
        val mean = sum / samples
        val variance = squares / samples - mean * mean
        if (diagnostic != null) {
            diagnostic.luminance = mean.toFloat()
            diagnostic.luminanceVariance = variance.toFloat()
            if (diagnostic.failure == null && (mean !in 0.12..0.89 || variance < 0.0025)) {
                diagnostic.failure = "LIGHTING_OR_CONTRAST"
            }
            return crop
        }
        return crop.takeIf { mean in 0.12..0.89 && variance >= 0.0025 }
    }

    fun liveProbability(frame: RgbFrame, face: FaceDetection): Float? {
        val box = face.box
        val scale = min(2.7f, min((frame.width - 1f) / box.width, (frame.height - 1f) / box.height))
        if (scale < 1f) return null
        val cropWidth = box.width * scale
        val cropHeight = box.height * scale
        val left = (box.centerX - cropWidth / 2).coerceIn(0f, max(0f, frame.width - 1f - cropWidth)).toInt()
        val top = (box.centerY - cropHeight / 2).coerceIn(0f, max(0f, frame.height - 1f - cropHeight)).toInt()
        val right = (left + cropWidth).toInt()
        val bottom = (top + cropHeight).toInt()
        val patch = frame.tensor(SPOOF_SIZE, bgr = true, inputScale = 1f) { x, y ->
            Point(
                ((x + 0.5f) * (right - left + 1) / SPOOF_SIZE + left - 0.5f).coerceIn(left.toFloat(), right.toFloat()),
                ((y + 0.5f) * (bottom - top + 1) / SPOOF_SIZE + top - 0.5f).coerceIn(top.toFloat(), bottom.toFloat()),
            )
        }
        return tensor(patch, SPOOF_SIZE).use { input ->
            antiSpoof.run(mapOf("patch" to input)).use { result ->
                val logits = result.floats("logits")
                val maximum = max(logits[0], max(logits[1], logits[2]))
                val live = exp(logits[1] - maximum)
                (live / (exp(logits[0] - maximum) + live + exp(logits[2] - maximum)))
                    .takeIf { it.isFinite() }
            }
        }
    }

    fun embed(crop: FloatArray): FloatArray? = tensor(crop, CROP_SIZE).use { input ->
        // Qualcomm's two-image graph performs flip augmentation internally.
        recognizer.run(mapOf("img1" to input, "img2" to input)).use { result ->
            val embeddings = result.floats("embeddings")
            unitEmbedding(FloatArray(128) { embeddings[it] })
        }
    }

    private fun tensor(values: FloatArray, size: Int): OnnxTensor =
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(values),
            longArrayOf(1, 3, size.toLong(), size.toLong()))

    private fun OrtSession.Result.floats(name: String): FloatBuffer =
        (get(name).get() as OnnxTensor).floatBuffer

    fun fallBackForFrameGaps() = sessions.forEach(OnnxFaceModel::fallBackForFrameGaps)

    override fun close() = closeSessions()

    private fun closeSessions() {
        sessions.asReversed().forEach { it.close() }
        sessions.clear()
    }

    private companion object {
        val anchors = buildList {
            for (step in listOf(8, 16, 32)) {
                for (y in step / 2 until DETECTOR_SIZE step step) {
                    for (x in step / 2 until DETECTOR_SIZE step step) {
                        val size = when (step) {
                            8 -> 16
                            16 -> 64
                            else -> 256
                        }
                        add(Anchor(x.toFloat(), y.toFloat(), size))
                        add(Anchor(x.toFloat(), y.toFloat(), size * 2))
                    }
                }
            }
        }
        // The square reference used by the Qualcomm v0.70.0 evaluation recipe.
        val reference = listOf(Point(38.2946f, 59.6963f), Point(73.5318f, 59.5014f),
            Point(56.0252f, 79.7366f), Point(41.5493f, 100.3655f), Point(70.7299f, 100.2041f))
        val referenceCenter = Point(reference.map { it.x }.average().toFloat(),
            reference.map { it.y }.average().toFloat())
    }
}

internal fun unitEmbedding(values: FloatArray): FloatArray? {
    val length = sqrt(values.sumOf { it.toDouble() * it })
    if (!length.isFinite() || length <= 0) return null
    return FloatArray(values.size) { (values[it] / length).toFloat() }
}

internal fun similarity(first: FloatArray, second: FloatArray): Float =
    first.indices.sumOf { first[it].toDouble() * second[it] }.toFloat()
