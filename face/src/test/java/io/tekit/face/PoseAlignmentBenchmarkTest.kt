package io.tekit.face

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/** Recognition comparison using camera-relative head angle labels and a fixed frontal gallery. */
class PoseAlignmentBenchmarkTest {
    @Test
    fun pointing04() {
        val path = System.getenv("TEKIT_FACE_POINTING04")
        assumeTrue("Set TEKIT_FACE_POINTING04 to the extracted dataset", path != null)
        val root = File(requireNotNull(path))
        val pattern = Regex("""person(?:ne)?(\d{2})([12])\d{2}([+-]\d+)([+-]\d+)\.jpg""", RegexOption.IGNORE_CASE)
        val labeled = root.walkTopDown().filter(File::isFile).mapNotNull { file ->
            val fields = pattern.matchEntire(file.name)?.groupValues ?: return@mapNotNull null
            LabeledImage(file, fields[1], fields[3].toFloat(), fields[4].toFloat(), fields[2])
        }.toList()
        val gallery = labeled.filter { it.session == "1" && it.pitch == 0f && it.yaw == 0f }
        val probes = labeled.filter { it.session == "2" && abs(it.pitch) <= 60f && abs(it.yaw) <= 45f }
        assertTrue("Expected all 15 Pointing'04 identities", gallery.map { it.identity }.toSet().size == 15)
        evaluate("pointing04", root, gallery, probes)
    }

    @Test
    fun mapir() {
        val path = System.getenv("TEKIT_FACE_MAPIR")
        assumeTrue("Set TEKIT_FACE_MAPIR to a prepared MAPIR TSV manifest", path != null)
        val manifest = File(requireNotNull(path))
        val root = checkNotNull(manifest.parentFile)
        val labeled = manifest.readLines().drop(1).filter(String::isNotBlank).map { line ->
            val (file, identity, pitch, yaw) = line.split('\t')
            LabeledImage(root.resolve(file), identity, pitch.toFloat(), yaw.toFloat(), "")
        }
        val gallery = labeled.groupBy(LabeledImage::identity).values.map { samples ->
            samples.minBy { it.pitch * it.pitch + it.yaw * it.yaw }
        }
        val galleryFiles = gallery.map { it.file }.toSet()
        val probes = labeled.filter { it.file !in galleryFiles && abs(it.pitch) <= 60f && abs(it.yaw) <= 45f }
        evaluate("mapir", root, gallery, probes)
    }

    private fun evaluate(name: String, output: File, galleryImages: List<LabeledImage>, probes: List<LabeledImage>) {
        val rows = mutableListOf<Comparison>()
        val partitions = galleryImages.map(LabeledImage::identity).distinct().sorted()
        FaceModels(File("models"), FaceBackend.CPU).use { models ->
            val gallery = galleryImages.mapNotNull { image ->
                val frame = read(image.file)
                val face = models.detect(frame).maxByOrNull(FaceDetection::confidence) ?: return@mapNotNull null
                val crop = models.alignedCrop(frame, face) ?: return@mapNotNull null
                val embedding = models.embed(crop) ?: return@mapNotNull null
                image.identity to embedding
            }.toMap()
            assertTrue("Too few usable frontal templates in $name: ${gallery.size}", gallery.size >= 5)
            println("$name enrolled=${gallery.size}/${galleryImages.size}")

            for (probe in probes.sortedBy { it.file.name }) {
                val owner = gallery[probe.identity] ?: continue
                val frame = read(probe.file)
                val face = models.detect(frame).maxByOrNull(FaceDetection::confidence)
                val enrollment = listOf(owner) + gallery.filterKeys { it != probe.identity }.values
                val scoreRows = Method.entries.filter { it != Method.FALLBACK }.associateWith { method ->
                    val crop = face?.let { models.alignedCrop(frame, it, lowAngle = method.relaxed,
                        alignment = method.alignment) }
                    val embedding = crop?.let(models::embed)
                    embedding?.let { enrollment.map { template -> similarity(embedding, template) } }
                }.toMutableMap()
                val eligible = listOfNotNull(scoreRows[Method.BASE], scoreRows[Method.EYE_AXIS],
                    scoreRows[Method.EYE_AXIS_SHEAR])
                scoreRows[Method.FALLBACK] = if (eligible.isEmpty()) null else {
                    List(enrollment.size) { index -> eligible.maxOf { it[index] } }
                }
                for ((method, scores) in scoreRows) {
                    val impostor = scores?.drop(1).orEmpty()
                    rows += Comparison(probe.identity, partitions.indexOf(probe.identity) >= partitions.size / 3,
                        probe.pitch, probe.yaw, face?.pitchHint()?.takeIf(Float::isFinite),
                        method, face != null, scores?.first(),
                        impostor.maxOrNull(), impostor.count { it >= THRESHOLD }, gallery.size - 1)
                }
            }
        }
        assertTrue("No low-angle probes in $name", rows.any { it.pitch >= 12f })
        println("$name threshold=$THRESHOLD metrics include probes rejected before matching")
        for ((cohort, subset) in listOf("all" to rows, "held-out-identities" to rows.filter(Comparison::heldOut))) {
            for ((group, views) in listOf(
                "level" to subset.filter { abs(it.pitch) < 12f },
                "below" to subset.filter { it.pitch >= 12f },
                "below-side" to subset.filter { it.pitch >= 12f && abs(it.yaw) >= 12f },
                "below-strong" to subset.filter { it.pitch >= 25f },
                "above" to subset.filter { it.pitch <= -12f },
            )) {
                for (method in Method.entries) {
                    val selected = views.filter { it.method == method }
                    println("$name $cohort $group $method detected=${selected.count(Comparison::detected)}/${selected.size} " +
                        "scored=${selected.count { it.ownerScore != null }}/${selected.size} " +
                        "owner=${selected.count { (it.ownerScore ?: -1f) >= THRESHOLD }}/${selected.size} " +
                        "impostor=${selected.sumOf(Comparison::impostorAccepts)}/${selected.sumOf(Comparison::impostorTrials)}")
                }
            }
        }
        output.resolve("$name-alignment.csv").bufferedWriter().use { writer ->
            writer.appendLine("identity,held_out,pitch,yaw,pitch_proxy,method,detected,owner_score,max_impostor_score,impostor_accepts,impostor_trials")
            rows.forEach { row ->
                writer.appendLine("${row.identity},${row.heldOut},${row.pitch},${row.yaw},${row.pitchProxy ?: ""},${row.method},${row.detected}," +
                    "${row.ownerScore ?: ""},${row.maxImpostor ?: ""},${row.impostorAccepts},${row.impostorTrials}")
            }
        }
    }

    private fun read(file: File): RgbFrame {
        val image = ImageIO.read(file)
        return RgbFrame(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
    }

    private enum class Method(val relaxed: Boolean, val alignment: CropAlignment) {
        BASE(false, CropAlignment.SIMILARITY),
        RELAXED(true, CropAlignment.SIMILARITY),
        EYE_AXIS(true, CropAlignment.EYE_AXIS),
        EYE_AXIS_SHEAR(true, CropAlignment.EYE_AXIS_SHEAR),
        FALLBACK(false, CropAlignment.SIMILARITY),
    }

    private data class LabeledImage(val file: File, val identity: String, val pitch: Float, val yaw: Float, val session: String)

    private data class Comparison(
        val identity: String, val heldOut: Boolean, val pitch: Float, val yaw: Float, val pitchProxy: Float?, val method: Method,
        val detected: Boolean, val ownerScore: Float?, val maxImpostor: Float?, val impostorAccepts: Int, val impostorTrials: Int,
    )

    private companion object {
        const val THRESHOLD = 0.74f
    }
}
