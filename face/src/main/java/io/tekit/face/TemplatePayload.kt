package io.tekit.face

import java.nio.ByteBuffer

/** Plaintext payload inside the encrypted owner record. */
internal object TemplatePayload {
    private const val EMBEDDING_SIZE = 128
    private const val LEGACY_BYTES = EMBEDDING_SIZE * Float.SIZE_BYTES
    private const val POSE_BYTES = 2 * Float.SIZE_BYTES
    private const val RECORD_BYTES = LEGACY_BYTES + POSE_BYTES
    private const val FORMAT_BYTES = Int.SIZE_BYTES
    private const val POSE_FORMAT = 0x46545032

    fun plausibleLength(size: Int, counts: IntRange): Boolean =
        counts.any { size == it * LEGACY_BYTES || size == FORMAT_BYTES + it * RECORD_BYTES }

    fun decode(bytes: ByteArray, counts: IntRange): List<FaceTemplate> {
        check(plausibleLength(bytes.size, counts)) { "Invalid owner template payload length" }
        val input = ByteBuffer.wrap(bytes)
        val legacy = bytes.size % LEGACY_BYTES == 0
        if (!legacy) check(input.int == POSE_FORMAT) { "Invalid owner template payload format" }
        val count = input.remaining() / if (legacy) LEGACY_BYTES else RECORD_BYTES
        return List(count) {
            val raw = FloatArray(EMBEDDING_SIZE) { input.float }
            val embedding = try {
                unitEmbedding(raw) ?: error("Invalid owner embedding")
            } finally {
                raw.fill(0f)
            }
            val pose = if (legacy) null else {
                val yaw = input.float
                val pitch = input.float
                if (yaw.isFinite() && pitch.isFinite()) FacePose(yaw, pitch) else null
            }
            FaceTemplate(embedding, pose)
        }
    }

    fun encode(templates: List<FaceTemplate>): ByteArray =
        ByteBuffer.allocate(FORMAT_BYTES + templates.size * RECORD_BYTES).apply {
            putInt(POSE_FORMAT)
            templates.forEach { template ->
                require(template.embedding.size == EMBEDDING_SIZE)
                template.embedding.forEach { putFloat(it) }
                putFloat(template.pose?.yaw ?: Float.NaN)
                putFloat(template.pose?.pitch ?: Float.NaN)
            }
        }.array()
}
