package app.tekit.daemon.mdm

import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AppListValidationTest {
    @Test
    fun acceptsAValidPayload() {
        val payload = AppListPayload(
            dataList = listOf(entry("com.example.one")),
            keepPackages = listOf("com.example.kept"),
            scope = listOf("com.example.old"),
        )

        assertEquals(payload, AppListValidation.validate(payload))
    }

    @Test
    fun normalizesKeepPackagesAndScope() {
        val payload = AppListPayload(
            dataList = emptyList(),
            keepPackages = listOf(" ", "com.example.one", "com.example.one", ""),
            scope = listOf("com.example.old", "", "com.example.old", Endpoints.APP_PACKAGE),
        )

        val validated = AppListValidation.validate(payload)

        assertEquals(listOf("com.example.one"), validated.keepPackages)
        assertEquals(listOf("com.example.old"), validated.scope)
    }

    @Test
    fun rejectsABlankPackageName() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(packageName = "")).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(packageName = " ")).code)
    }

    @Test
    fun rejectsIllegalPackageNameCharacters() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(packageName = "com.example/bad")).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(packageName = "com.example bad")).code)
    }

    @Test
    fun rejectsAPackageNameLongerThanTheLimit() {
        val packageName = "a".repeat(AppListValidation.MAX_PACKAGE_NAME_LENGTH + 1)

        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(packageName = packageName)).code)
    }

    @Test
    fun acceptsTheLongestPackageName() {
        val packageName = "a".repeat(AppListValidation.MAX_PACKAGE_NAME_LENGTH)

        AppListValidation.validate(payload(entry(packageName = packageName)))
    }

    @Test
    fun rejectsDuplicateDataListPackages() {
        assertEquals(
            ErrorCode.BAD_REQUEST,
            failureOf(entry("com.example.one"), entry("com.example.one")).code,
        )
    }

    @Test
    fun rejectsANonPositiveVersionCode() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(versionCode = 0)).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(versionCode = -1)).code)
    }

    @Test
    fun rejectsAUppercaseOrShortDigest() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(md5 = "0123456789ABCDEF0123456789abcdef")).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(md5 = "abc")).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(signature = "0123456789ABCDEF0123456789ABCDEF")).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(signature = "abc")).code)
    }

    @Test
    fun rejectsANonFiniteRating() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(rating = Double.NaN)).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(rating = Double.POSITIVE_INFINITY)).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(rating = Double.MAX_VALUE)).code)
    }

    @Test
    fun rejectsANegativeSize() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(entry(size = -1L)).code)
    }

    @Test
    fun rejectsABadPackageInKeepPackagesOrScope() {
        val keep = AppListPayload(emptyList(), listOf("com/example"), emptyList())
        val scope = AppListPayload(emptyList(), emptyList(), listOf("com/example"))

        assertEquals(ErrorCode.BAD_REQUEST, failureOf(keep).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(scope).code)
    }

    @Test
    fun rejectsMoreThanTheEntryLimit() {
        val entries = (1..AppListValidation.MAX_ENTRIES + 1).map { entry("com.example.$it") }

        assertEquals(ErrorCode.BAD_REQUEST, failureOf(*entries.toTypedArray()).code)
    }

    @Test
    fun acceptsTheEntryLimit() {
        val entries = (1..AppListValidation.MAX_ENTRIES).map { entry("com.example.$it") }

        AppListValidation.validate(payload(*entries.toTypedArray()))
    }

    private fun failureOf(vararg entries: AppListEntry): RpcException = failureOf(payload(*entries))

    private fun failureOf(payload: AppListPayload): RpcException = assertThrows(RpcException::class.java) {
        AppListValidation.validate(payload)
    }

    private fun payload(vararg entries: AppListEntry): AppListPayload = AppListPayload(
        dataList = entries.toList(),
        keepPackages = emptyList(),
        scope = emptyList(),
    )

    private fun entry(
        packageName: String = "com.example.one",
        versionCode: Int = 1,
        md5: String = MD5,
        signature: String = SIGNATURE,
        rating: Double = 4.5,
        size: Long = 1_024L,
    ): AppListEntry = AppListEntry(
        appId = 42L,
        name = "Example",
        iconUrl = "https://example.test/icon.png",
        packageName = packageName,
        downloadUrl = "https://example.test/app.apk",
        signature = signature,
        md5 = md5,
        size = size,
        versionCode = versionCode,
        versionName = "1.0",
        rating = rating,
        source = 2,
    )

    private companion object {
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
    }
}
