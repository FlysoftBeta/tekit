package io.tekit.face

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random

/** Deterministic multi-template comparison with photos held out from each owner's gallery. */
class LfwPoseBenchmarkTest {
    @Test
    fun heldOutViews() {
        val path = System.getenv("TEKIT_FACE_LFW")
        assumeTrue("Set TEKIT_FACE_LFW to the extracted LFW directory", path != null)
        val root = File(requireNotNull(path))
        val cohort = System.getenv("TEKIT_FACE_LFW_POSE_COHORT") ?: "development"
        require(cohort == "development" || cohort == "held-out")
        val identities = requireNotNull(root.resolve("lfw_funneled").listFiles()).filter { it.isDirectory }
            .sortedBy { it.name }
            .mapNotNull { folder ->
                val files = folder.listFiles { file -> file.extension.equals("jpg", ignoreCase = true) }
                    ?.sortedBy { it.name }.orEmpty()
                files.takeIf { it.size >= 14 }?.shuffled(Random(folder.name.hashCode()))?.take(14)
            }.shuffled(Random(7))
        val filesByOwner = if (cohort == "development") identities.take(72) else identities.drop(72)

        var facesScored = 0
        var selectedProbes = 0
        val galleries = FaceModels(File("models"), FaceBackend.CPU).use { models ->
            filesByOwner.mapNotNull { files ->
                val samples = files.map { read(models, it) }
                facesScored += samples.count { it != null }
                val pool = samples.take(8).filterNotNull().toMutableList()
                if (pool.size < 5) return@mapNotNull null
                val enrolled = listOf(FacePose(0f, 0.53f), FacePose(0.25f, 0.53f),
                    FacePose(-0.25f, 0.53f), FacePose(0f, 0.30f), FacePose(0f, 0.65f)).map { target ->
                    val best = pool.minBy { target.distanceTo(checkNotNull(it.pose)) }
                    pool.remove(best)
                    best
                }
                val holdout = samples.drop(8).filterNotNull()
                selectedProbes += 6
                Gallery(enrolled, holdout)
            }
        }
        assertTrue("Need multiple identities and scorable held-out probes",
            galleries.size > 1 && galleries.any { it.holdout.isNotEmpty() })

        val rows = mutableListOf<Row>()
        for ((owner, gallery) in galleries.withIndex()) {
            for ((probeId, probe) in gallery.holdout.withIndex()) {
                val pose = checkNotNull(probe.pose)
                val view = when {
                    pose.pitch < 0.30f -> "low_pitch"
                    abs(pose.yaw) >= 0.15f -> "side"
                    else -> "front"
                }
                for ((candidate, target) in galleries.withIndex()) {
                    val enrollment = target.enrollment
                    rows += Row(owner, probeId, candidate, view,
                        checkNotNull(PoseMatcher.maximum(probe.embedding, enrollment)),
                        checkNotNull(PoseMatcher.neighbors(probe.embedding, pose, enrollment)),
                        checkNotNull(PoseMatcher.prototype(probe.embedding, pose, enrollment)),
                        checkNotNull(PoseMatcher.sideAugmented(probe.embedding, pose, enrollment)))
                }
            }
        }
        val genuine = rows.filter { it.owner == it.candidate }
        val impostors = rows.filter { it.owner != it.candidate }
        println("LFW pose cohort=$cohort images=${filesByOwner.size * 14} scorable=$facesScored " +
            "enrolledIdentities=${galleries.size} scorableHoldouts=${genuine.size}/$selectedProbes " +
            "impostorComparisons=${impostors.size}")
        val scorers = listOf("maximum" to { row: Row -> row.maximum },
            "neighbors" to { row: Row -> row.neighbors }, "prototype" to { row: Row -> row.prototype },
            "side_augmented" to { row: Row -> row.sideAugmented })
        for (threshold in listOf(0.74f, 0.62f)) {
            for ((name, score) in scorers) {
                val views = genuine.groupBy(Row::view).toSortedMap().entries.joinToString(" ") { (view, group) ->
                    "$view=${group.count { score(it) >= threshold }}/${group.size}"
                }
                println("LFW pose $name threshold=$threshold owner=${genuine.count { score(it) >= threshold }}/${genuine.size} " +
                    "impostor=${impostors.count { score(it) >= threshold }}/${impostors.size} $views")
            }
        }
        val filename = if (cohort == "development") "pose-comparisons.csv" else "pose-comparisons-held-out.csv"
        root.resolve(filename).bufferedWriter().use { output ->
            output.appendLine("owner,probe,candidate,view,maximum,neighbors,prototype,side_augmented")
            rows.forEach {
                output.appendLine("${it.owner},${it.probe},${it.candidate},${it.view},${it.maximum}," +
                    "${it.neighbors},${it.prototype},${it.sideAugmented}")
            }
        }
    }

    private fun read(models: FaceModels, file: File): FaceTemplate? {
        val image = ImageIO.read(file)
        val frame = RgbFrame(image.width, image.height,
            image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
        val face = models.detect(frame).maxByOrNull { it.confidence } ?: return null
        val pose = face.pose() ?: return null
        val crop = models.alignedCrop(frame, face) ?: return null
        val embedding = models.embed(crop) ?: return null
        return FaceTemplate(embedding, pose)
    }

    private data class Gallery(val enrollment: List<FaceTemplate>, val holdout: List<FaceTemplate>)

    private data class Row(
        val owner: Int, val probe: Int, val candidate: Int, val view: String,
        val maximum: Float, val neighbors: Float, val prototype: Float, val sideAugmented: Float,
    )
}
