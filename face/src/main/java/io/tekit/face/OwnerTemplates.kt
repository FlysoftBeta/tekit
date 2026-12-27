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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class OwnerTemplates(context: Context) {
    private val file = AtomicFile(context.noBackupFilesDir.resolve("face-owner-v1"))
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun load(): List<FloatArray> {
        val encrypted = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        check(encrypted.size == IV_LENGTH + 16 + SAMPLE_COUNT * 128 * 4) { "Invalid owner template file" }
        val key = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            ?: error("Owner template key is unavailable")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOf(IV_LENGTH)))
        val plaintext = cipher.doFinal(encrypted, IV_LENGTH, encrypted.size - IV_LENGTH)
        try {
            return DataInputStream(plaintext.inputStream()).use { input ->
                List(SAMPLE_COUNT) {
                    unitEmbedding(FloatArray(128) { input.readFloat() })
                        ?: error("Invalid owner embedding")
                }
            }
        } finally {
            plaintext.fill(0)
        }
    }

    fun save(templates: List<FloatArray>) {
        require(templates.size == SAMPLE_COUNT && templates.all { it.size == 128 })
        val key = keyStore.getKey(KEY_ALIAS, null) as? SecretKey ?: createKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val stream = file.startWrite()
        try {
            stream.write(cipher.iv)
            val plaintext = ByteBuffer.allocate(SAMPLE_COUNT * 128 * Float.SIZE_BYTES).apply {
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
        keyStore.deleteEntry(KEY_ALIAS)
    }

    private fun createKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val KEY_ALIAS = "tekit.face.qualcomm-mobile-facenet.v0.70.0.align-v1"
    }
}
