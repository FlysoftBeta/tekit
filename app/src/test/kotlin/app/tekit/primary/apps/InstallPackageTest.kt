package app.tekit.primary.apps

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallPackageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val device = DeviceTraits(
        abis = listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
        densityDpi = 280,
        languages = listOf("zh"),
    )

    @Test
    fun theManifestIdentityIsReadInBothStringEncodings() {
        for (utf8 in listOf(true, false)) {
            assertEquals(
                ApkManifest("com.example.app", null),
                ApkManifest.parse(manifest("com.example.app", null, utf8)),
            )
            assertEquals(
                ApkManifest("com.example.app", "config.zh"),
                ApkManifest.parse(manifest("com.example.app", "config.zh", utf8)),
            )
        }
    }

    @Test
    fun aMalformedManifestIsAnIoFailure() {
        val bytes = manifest("com.example.app", null, true)
        assertThrows(IOException::class.java) { ApkManifest.parse(ByteArray(0)) }
        assertThrows(IOException::class.java) { ApkManifest.parse("<manifest/>".toByteArray()) }
        assertThrows(IOException::class.java) { ApkManifest.parse(bytes.copyOf(bytes.size / 2)) }
    }

    @Test
    fun theDefaultsAreTheSplitsOfThisDevice() {
        assertEquals(
            setOf("config.arm64_v8a", "config.xhdpi", "config.zh", "camera", "camera.config.hdpi"),
            defaults(
                "config.arm64_v8a", "config.armeabi_v7a", "config.x86_64",
                "config.hdpi", "config.xhdpi", "config.xxhdpi",
                "config.en", "config.zh",
                "camera", "camera.config.hdpi", "camera.config.mdpi",
            ),
        )
    }

    @Test
    fun theSecondAbiIsUsedWhenTheFirstIsMissing() {
        assertEquals(setOf("config.armeabi_v7a"), defaults("config.armeabi_v7a", "config.x86"))
    }

    @Test
    fun theAbiIsOneThatEveryModuleOffers() {
        assertEquals(
            setOf("config.armeabi_v7a", "camera", "camera.config.armeabi_v7a"),
            defaults(
                "config.arm64_v8a", "config.armeabi_v7a", "camera", "camera.config.armeabi_v7a",
            ),
        )
    }

    @Test
    fun anUnsupportedAbiIsRefused() {
        assertThrows(InstallPackageException::class.java) { defaults("config.x86") }
    }

    @Test
    fun anUpdateKeepsTheInstalledLanguages() {
        val plan = SplitSelection.plan(
            listOf("config.en", "config.fr", "config.zh", "config.xhdpi", "config.xxhdpi"),
            device,
            installed = setOf("config.fr", "config.xxhdpi"),
        )
        assertEquals(setOf("config.fr", "config.zh", "config.xhdpi"), plan.defaults)
    }

    @Test
    fun aTextureFormatIsNotALanguage() {
        assertEquals(setOf("config.atc"), defaults("config.atc"))
    }

    @Test
    fun aFeatureAndItsConfigurationsAreToggledTogether() {
        val plan = SplitSelection.plan(
            listOf("config.zh", "camera", "camera.config.zh", "camera.config.en"),
            device,
        )
        assertEquals(setOf("config.zh"), plan.toggle(plan.defaults, "camera"))
        assertEquals(plan.defaults, plan.toggle(setOf("config.zh"), "camera"))
        assertEquals(
            setOf("camera", "camera.config.en"),
            plan.toggle(emptySet(), "camera.config.en"),
        )
        assertEquals(setOf("config.zh", "camera"), plan.toggle(plan.defaults, "camera.config.zh"))
    }

    @Test
    fun missingNativeCodeAndBitmapsAreReported() {
        val plan = SplitSelection.plan(
            listOf("config.arm64_v8a", "config.x86", "config.hdpi", "camera", "camera.config.hdpi"),
            device,
        )
        assertEquals(emptySet<SplitKind>(), plan.missing(plan.defaults))
        assertEquals(emptySet<SplitKind>(), plan.missing(plan.toggle(plan.defaults, "camera")))
        assertEquals(
            setOf(SplitKind.DENSITY),
            plan.missing(plan.toggle(plan.defaults, "camera.config.hdpi")),
        )
        assertEquals(
            setOf(SplitKind.ABI),
            plan.missing(plan.defaults - "config.arm64_v8a" + "config.x86"),
        )
    }

    @Test
    fun obsoleteLanguageCodesMatchTheirReplacement() {
        val hebrew = device.copy(languages = listOf("he"))
        assertEquals(
            setOf("config.iw"),
            SplitSelection.plan(listOf("config.iw", "config.en"), hebrew).defaults,
        )
    }

    @Test
    fun anUnknownQualifierIsKept() {
        assertEquals(setOf("config.etc1_rgb8"), defaults("config.etc1_rgb8"))
    }

    @Test
    fun ambiguousBundlesAreRefused() {
        listOf(
            apks("config.zh"),
            apks(null, null),
            apks(null, "config.zh", "config.zh"),
        ).forEach { bundle ->
            assertThrows(InstallPackageException::class.java) { SplitSelection.base(bundle) }
        }
        val other = BundleApk("other.apk", ApkManifest("com.example.other", "config.zh"))
        assertThrows(InstallPackageException::class.java) {
            SplitSelection.base(apks(null) + other)
        }
    }

    @Test
    fun aBundletoolArchiveUsesItsSplitsAndTheFirstVariant() {
        assertEquals(
            listOf("splits/base-master.apk", "splits/base-master_2.apk"),
            InstallPackages.installableApks(
                listOf(
                    "toc.pb",
                    "splits/base-master.apk",
                    "splits/base-master_2.apk",
                    "standalones/standalone-x86.apk",
                ),
            ),
        )
        val base = ApkManifest("com.example.app", null)
        val x86 = BundleApk("splits/base-x86.apk", ApkManifest("com.example.app", "config.x86"))
        val x64 = BundleApk("splits/base-x86_64.apk", ApkManifest("com.example.app", "config.x86_64"))
        val first = BundleApk("splits/base-master.apk", base)
        assertEquals(
            setOf(first, x86, x64),
            InstallPackages.firstVariants(
                listOf(BundleApk("splits/base-master_2.apk", base), first, x86, x64),
            ).toSet(),
        )
    }

    @Test
    fun theFormatIsRecognisedFromTheContent() {
        assertNull(InstallPackages.bundleEntries(zip("AndroidManifest.xml", "lib/inner.apk")))

        val xapk = InstallPackages.bundleEntries(
            zip("manifest.json", "com.example.app.apk", "Android/obb/com.example.app/main.1.com.example.app.obb"),
        )!!
        assertEquals(listOf("com.example.app.apk"), xapk.apks)
        assertEquals(listOf("Android/obb/com.example.app/main.1.com.example.app.obb"), xapk.expansions)
        assertEquals(CONTENT.size.toLong(), xapk.expansionSize)

        assertThrows(InstallPackageException::class.java) { InstallPackages.bundleEntries(zip("readme.txt")) }
        val encrypted = folder.newFile().apply { writeBytes(ByteArray(64) { 1 }) }
        assertThrows(InstallPackageException::class.java) { InstallPackages.bundleEntries(encrypted) }
    }

    @Test
    fun expansionsStayInsideTheTargetDirectory() {
        val archive = zip("Android/obb/a/main.1.a.obb", "x/../../patch.1.a.obb")
        val target = File(folder.root, "obb/a")

        Expansions(archive, listOf("Android/obb/a/main.1.a.obb", "x/../../patch.1.a.obb"), 0L).write(target)

        assertEquals(setOf("main.1.a.obb", "patch.1.a.obb"), target.list()!!.toSet())
        assertArrayEquals(CONTENT, File(target, "main.1.a.obb").readBytes())
    }

    @Test
    fun thePickerAcceptsEveryPackageExtension() {
        listOf("a.apk", "a.APKS", "a.apkm", "a.b.xapk").forEach {
            assertTrue(it, InstallPackages.isPackageFile(it))
        }
        assertFalse(InstallPackages.isPackageFile("a.apk.zip"))
    }

    private fun defaults(vararg splits: String): Set<String> =
        SplitSelection.plan(splits.toList(), device).defaults

    private fun apks(vararg splits: String?): List<BundleApk> =
        splits.mapIndexed { index, split -> BundleApk("$index.apk", ApkManifest("com.example.app", split)) }

    private fun zip(vararg names: String): File =
        folder.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use { output ->
                names.forEach {
                    output.putNextEntry(ZipEntry(it))
                    output.write(CONTENT)
                    output.closeEntry()
                }
            }
        }

    /** A compiled manifest with one root element, in the layout aapt writes. */
    private fun manifest(packageName: String, split: String?, utf8: Boolean): ByteArray {
        val attributes = listOfNotNull("package" to packageName, split?.let { "split" to it })
        val strings = listOf("manifest") + attributes.flatMap { listOf(it.first, it.second) }
        val data = ByteArrayOutputStream()
        val offsets = strings.map { text ->
            data.size().also {
                if (utf8) {
                    data.write(byteArrayOf(text.length.toByte(), text.length.toByte()))
                    data.write(text.toByteArray() + 0)
                } else {
                    data.write(byteArrayOf(text.length.toByte(), 0))
                    data.write(text.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0))
                }
            }
        }
        while (data.size() % 4 != 0) data.write(0)
        val poolSize = 28 + offsets.size * 4 + data.size()
        val elementSize = 36 + attributes.size * 20
        val buffer = ByteBuffer.allocate(8 + poolSize + elementSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(0x0003).putShort(8).putInt(buffer.capacity())
        buffer.putShort(0x0001).putShort(28).putInt(poolSize)
        buffer.putInt(strings.size).putInt(0).putInt(if (utf8) 0x100 else 0)
        buffer.putInt(28 + offsets.size * 4).putInt(0)
        offsets.forEach(buffer::putInt)
        buffer.put(data.toByteArray())
        buffer.putShort(0x0102).putShort(16).putInt(elementSize).putInt(1).putInt(-1)
        buffer.putInt(-1).putInt(0)
        buffer.putShort(20).putShort(20).putShort(attributes.size.toShort())
        buffer.putShort(0).putShort(0).putShort(0)
        attributes.forEachIndexed { index, _ ->
            buffer.putInt(-1).putInt(1 + index * 2).putInt(2 + index * 2)
            buffer.putShort(8).put(0).put(3).putInt(2 + index * 2)
        }
        return buffer.array()
    }

    private companion object {
        val CONTENT = "content".toByteArray()
    }
}
