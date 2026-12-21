package app.tekit.primary.update

import app.tekit.BuildConfig
import app.tekit.primary.apps.ApkStream
import app.tekit.primary.apps.StreamedApk
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ReleasePackageTest {
    @Test
    fun wholeArchiveAndVolumesCarryTheSignedReleaseApk() {
        val releasePath = System.getenv("TEKIT_RELEASE_DIR")
        val apkPath = System.getenv("TEKIT_RELEASE_APK")
        assumeTrue(
            "Set TEKIT_RELEASE_DIR and TEKIT_RELEASE_APK to check release artifacts",
            releasePath != null || apkPath != null,
        )
        val releaseDir = File(checkNotNull(releasePath) { "TEKIT_RELEASE_DIR is required" })
        check(releaseDir.isAbsolute && releaseDir.isDirectory) { "TEKIT_RELEASE_DIR must be an absolute directory" }
        val signedApk = File(checkNotNull(apkPath) { "TEKIT_RELEASE_APK is required" })
        check(signedApk.isAbsolute && signedApk.isFile) { "TEKIT_RELEASE_APK must be an absolute APK path" }

        val archiveName = "tekit-${BuildConfig.PRODUCT_VERSION}-${BuildConfig.VERSION_CODE}.tar.zst"
        val archive = releaseDir.resolve(archiveName)
        val volumes = checkNotNull(releaseDir.resolve("volumes").listFiles()) { "Missing volumes directory" }
            .filter { it.isFile && it.name.startsWith("$archiveName.") && UpdatePackage.volumeIndex(it.name) != null }
            .sortedBy { UpdatePackage.volumeIndex(it.name) }
        assertTrue("Missing release volumes", volumes.isNotEmpty())
        assertEquals(volumes.indices.toList(), volumes.map { UpdatePackage.volumeIndex(it.name) })

        val expected = signedApk.inputStream().use(::inspect)
        assertEquals(signedApk.length(), expected.apk.size)
        val signer = checkNotNull(expected.apk.signature) { "The reference APK has no signer certificate" }

        val whole = UpdatePackage.readApk(
            archive,
            nextVolume = { error("Whole archive requested volume $it") },
            consume = ::inspect,
        )
        assertReleaseApk(expected, whole, signer)

        val requested = mutableListOf<Int>()
        val split = UpdatePackage.readApk(
            volumes.first(),
            nextVolume = { number ->
                requested += number
                volumes.getOrNull(number - 1) ?: error("Missing release volume $number")
            },
            consume = ::inspect,
        )
        assertEquals((2..volumes.size).toList(), requested)
        assertReleaseApk(expected, split, signer)
    }

    private fun assertReleaseApk(expected: InspectedApk, actual: InspectedApk, signer: String) {
        val apk = actual.apk
        assertArrayEquals(expected.sha256, actual.sha256)
        assertEquals(expected.apk.md5, apk.md5)
        assertEquals(expected.apk.size, apk.size)
        assertNull(apk.manifest.split)
        val versionCode = checkNotNull(apk.manifest.versionCode)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), versionCode)
        val productVersion = checkNotNull(apk.productVersion)
        assertEquals(BuildConfig.PRODUCT_VERSION, productVersion)
        SelfUpdatePolicy.validate(
            SelfApk(
                packageName = apk.manifest.packageName,
                versionCode = versionCode.toInt(),
                versionName = checkNotNull(apk.manifest.versionName),
                productVersion = productVersion,
                signature = checkNotNull(apk.signature),
                md5 = apk.md5,
                size = apk.size,
            ),
            InstalledSelf(BuildConfig.VERSION_CODE.toLong(), BuildConfig.PRODUCT_VERSION, signer),
        )
    }

    private fun inspect(input: InputStream): InspectedApk {
        val digest = MessageDigest.getInstance("SHA-256")
        val apk = ApkStream.read(
            DigestInputStream(input, digest),
            maxBytes = UpdatePackage.MAX_APK_BYTES,
            readTekitVersion = true,
        )
        return InspectedApk(apk, digest.digest())
    }

    private class InspectedApk(val apk: StreamedApk, val sha256: ByteArray)
}
