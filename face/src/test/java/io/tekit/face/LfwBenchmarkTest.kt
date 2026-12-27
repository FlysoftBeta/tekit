package io.tekit.face

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/** Optional recognition benchmark against the LFW funneled development test split. */
class LfwBenchmarkTest {
    @Test
    fun verificationOnPublicPairs() {
        val dataPath = System.getenv("TEKIT_FACE_LFW")
        assumeTrue("Set TEKIT_FACE_LFW to the extracted LFW directory", dataPath != null)
        val data = File(requireNotNull(dataPath))
        val images = data.resolve("lfw_funneled")
        val pairs = data.resolve("pairsDevTest.txt").readLines().drop(1).filter { it.isNotBlank() }
            .map { it.trim().split(Regex("\\s+")) }
        val limit = System.getenv("TEKIT_FACE_LFW_PAIRS_PER_CLASS")?.toInt() ?: Int.MAX_VALUE
        val same = pairs.filter { it.size == 3 }.take(limit)
        val different = pairs.filter { it.size == 4 }.take(limit)
        val genuine = mutableListOf<Float>()
        val impostors = mutableListOf<Float>()
        val frontalToSide = mutableListOf<Float>()
        val memo = mutableMapOf<File, Observation?>()
        var detected = 0
        var cropped = 0
        FaceModels(File("models"), FaceBackend.CPU).use { models ->
            fun observe(file: File): Observation? {
                if (memo.containsKey(file)) return memo[file]
                val bitmap = ImageIO.read(file)
                val frame = RgbFrame(bitmap.width, bitmap.height,
                    bitmap.getRGB(0, 0, bitmap.width, bitmap.height, null, 0, bitmap.width))
                val face = models.detect(frame).maxByOrNull { it.confidence }
                if (face != null) detected++
                val crop = face?.let { models.alignedCrop(frame, it) }
                if (crop != null) cropped++
                val embedding = crop?.let(models::embed)
                val observation = if (embedding != null) Observation(embedding, face!!.yawHint()) else null
                memo[file] = observation
                return observation
            }
            for (pair in same + different) {
                val isGenuine = pair.size == 3
                val first = observe(images.resolve(imageName(pair[0], pair[1])))
                val second = observe(images.resolve(if (isGenuine) imageName(pair[0], pair[2])
                    else imageName(pair[2], pair[3])))
                if (first != null && second != null) {
                    val score = similarity(first.embedding, second.embedding)
                    if (isGenuine) {
                        genuine += score
                        if ((abs(first.yaw) <= 0.12f && abs(second.yaw) in 0.15f..0.34f) ||
                            (abs(second.yaw) <= 0.12f && abs(first.yaw) in 0.15f..0.34f)) {
                            frontalToSide += score
                        }
                    } else {
                        impostors += score
                    }
                }
            }
        }
        println("LFW images=${memo.size} detected=$detected qualityAccepted=$cropped")
        println("LFW pairs scored same=${genuine.size}/${same.size} different=${impostors.size}/${different.size}")
        for (threshold in listOf(0.30f, 0.45f, 0.62f, 0.74f)) {
            println("LFW cosine $threshold genuineMatches=${genuine.count { it >= threshold }}/${genuine.size} " +
                "impostorMatches=${impostors.count { it >= threshold }}/${impostors.size} " +
                "frontSideGenuineMatches=${frontalToSide.count { it >= threshold }}/${frontalToSide.size}")
        }
        assertTrue("Both pair classes must produce scores", genuine.isNotEmpty() && impostors.isNotEmpty())
    }

    private data class Observation(val embedding: FloatArray, val yaw: Float)

    private fun imageName(name: String, index: String) = "$name/${name}_${index.padStart(4, '0')}.jpg"
}
