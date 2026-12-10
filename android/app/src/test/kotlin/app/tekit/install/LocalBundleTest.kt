package app.tekit.install

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalBundleTest {
    private fun manifest(name: String): ByteArray =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("apk-manifest/$name")).use { it.readBytes() }

    @Test
    fun `reads the package and split of aapt2 manifests`() {
        assertEquals(ApkIdentity("com.example.bundle", null), ApkManifest.parse(manifest("base.bin")))
        assertEquals(
            ApkIdentity("com.example.bundle", "config.arm64_v8a"),
            ApkManifest.parse(manifest("split.bin")),
        )
    }

    @Test
    fun `rejects bytes that are not binary XML`() {
        assertNull(ApkManifest.parse("<manifest/>".toByteArray()))
    }

    @Test
    fun `selects the best ABI, the nearest density and the user's languages`() {
        val names = listOf(
            "config.arm64_v8a", "config.armeabi_v7a", "config.x86",
            "config.hdpi", "config.xhdpi", "config.xxhdpi",
            "config.zh", "config.en", "config.de",
            "feature_camera", "config.night",
        )
        val device = DeviceProfile(abis = listOf("arm64-v8a", "armeabi-v7a"), densityDpi = 400, languages = setOf("zh"))
        val selected = SplitDefaults.classify(names.map { File(it) to it }, device)
            .filter { it.recommended }
            .map { it.name }
            .toSet()
        assertEquals(setOf("config.arm64_v8a", "config.xxhdpi", "config.zh", "feature_camera", "config.night"), selected)
    }

    @Test
    fun `a density tie goes to the higher bucket`() {
        val device = DeviceProfile(abis = listOf("x86_64"), densityDpi = 400, languages = emptySet())
        val splits = SplitDefaults.classify(listOf("config.xhdpi", "config.xxhdpi").map { File(it) to it }, device)
        assertEquals(listOf("config.xxhdpi"), splits.filter { it.recommended }.map { it.name })
    }
}
