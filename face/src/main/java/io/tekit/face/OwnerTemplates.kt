package io.tekit.face

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.tekit.face.EnrollmentSamples.Companion.SAMPLE_COUNT
import java.io.DataInputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class OwnerTemplates(context: Context, private val lowAngle: Boolean = false) {
    private val file = AtomicFile(context.noBackupFilesDir.resolve(
        if (lowAngle) "face-owner-low-angle-v1" else "face-owner-v1",
    ))
    private val keyAlias = if (lowAngle) "$KEY_ALIAS.low-angle-v1" else KEY_ALIAS
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun binding(): ByteArray = MessageDigest.getInstance("SHA-256").digest(file.readFully())

    fun load(binding: ByteArray = byteArrayOf()): List<FloatArray> {
        require(lowAngle == binding.isNotEmpty())
        val encrypted = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        if (!encrypted.copyOf(binding.size).contentEquals(binding)) return emptyList()
        val headerSize = binding.size + IV_LENGTH
        val payloadBytes = encrypted.size - headerSize - 16
        val count = payloadBytes / EMBEDDING_BYTES
        check(payloadBytes % EMBEDDING_BYTES == 0 && validCount(count)) { "Invalid owner template file" }
        val key = keyStore.getKey(keyAlias, null) as? SecretKey
            ?: error("Owner template key is unavailable")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOfRange(binding.size, headerSize)))
        if (binding.isNotEmpty()) cipher.updateAAD(binding)
        val plaintext = cipher.doFinal(encrypted, headerSize, encrypted.size - headerSize)
        try {
            return DataInputStream(plaintext.inputStream()).use { input ->
                List(count) {
                    unitEmbedding(FloatArray(128) { input.readFloat() })
                        ?: error("Invalid owner embedding")
                }
            }
        } finally {
            plaintext.fill(0)
        }
    }

    fun save(templates: List<FloatArray>, binding: ByteArray = byteArrayOf()) {
        require(lowAngle == binding.isNotEmpty())
        require(validCount(templates.size) && templates.all { it.size == 128 })
        val key = keyStore.getKey(keyAlias, null) as? SecretKey ?: createKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        if (binding.isNotEmpty()) cipher.updateAAD(binding)
        val stream = file.startWrite()
        try {
            stream.write(binding)
            stream.write(cipher.iv)
            val plaintext = ByteBuffer.allocate(templates.size * EMBEDDING_BYTES).apply {
                templates.forEach { embedding -> embedding.forEach { putFloat(it) } }
            }.array()
            try {
                stream.write(cipher.doFinal(plaintext))
            } finally {
                plaintext.fill(0)
            }
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }

    fun clear() {
        file.delete()
        keyStore.deleteEntry(keyAlias)
    }

    private fun validCount(count: Int) =
        if (lowAngle) count in LowAngleEnrollment.MIN_TEMPLATES..LowAngleEnrollment.MAX_TEMPLATES else count == SAMPLE_COUNT

    private fun createKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val EMBEDDING_BYTES = 128 * Float.SIZE_BYTES
        private const val KEY_ALIAS = "tekit.face.qualcomm-mobile-facenet.v0.70.0.align-v1"
    }
}
