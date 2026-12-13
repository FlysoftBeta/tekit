package app.tekit.daemon.update

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateRowTest {
    @Test
    fun mapsTheTargetApkOntoTheSelfRow() {
        val row = UpdateRow.target(request(), borrowed = null)

        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals("tekit", row.name)
        assertNull(row.iconUrl)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals(Endpoints.SELF_DOWNLOAD_PREFIX + MD5 + ".apk", row.downloadUrl)
        assertEquals(0, row.type)
        assertEquals(SIZE, row.size)
        assertEquals(VERSION_CODE, row.versionCode)
        assertEquals(VERSION_NAME, row.versionName)
        assertEquals(SIGNATURE, row.signature)
        assertEquals(MD5, row.md5)
        assertEquals(5.0f, row.rating, 0.0f)
    }

    @Test
    fun borrowsTheDisplayIdentityOfAnotherRow() {
        val row = UpdateRow.target(request(), borrowed = "Some Classroom App" to 2)

        assertEquals("Some Classroom App", row.name)
        assertEquals(2, row.type)
        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals(VERSION_CODE, row.versionCode)
        assertEquals(MD5, row.md5)
    }

    @Test
    fun rewriteTakesTheVersionPackageManagerReports() {
        val target = targetRow()

        val actual = UpdateRow.rewrite(target, installedVersionCode = 56, installedVersionName = "1.6.1")

        assertEquals(56, actual.versionCode)
        assertEquals("1.6.1", actual.versionName)
    }

    @Test
    fun rewriteKeepsTheTargetSignatureMd5AndSize() {
        val target = targetRow()

        val actual = UpdateRow.rewrite(target, installedVersionCode = 56, installedVersionName = "1.6.1")

        assertEquals(SIGNATURE, actual.signature)
        assertEquals(MD5, actual.md5)
        assertEquals(SIZE, actual.size)
    }

    @Test
    fun rewriteKeepsTheTargetIdentityAndDownloadUrl() {
        val target = targetRow(borrowed = "Some Classroom App" to 2)

        val actual = UpdateRow.rewrite(target, installedVersionCode = 56, installedVersionName = "1.6.1")

        assertEquals(Endpoints.SELF_APP_ID, actual.appId)
        assertEquals(Endpoints.APP_PACKAGE, actual.packageName)
        assertEquals("Some Classroom App", actual.name)
        assertEquals(2, actual.type)
        assertEquals(target.downloadUrl, actual.downloadUrl)
        assertEquals(5.0f, actual.rating, 0.0f)
    }

    @Test
    fun rewriteLeavesAnAlreadyMatchingRowUnchanged() {
        val target = targetRow()

        val actual = UpdateRow.rewrite(target, VERSION_CODE, VERSION_NAME)

        assertEquals(target, actual)
    }

    private fun targetRow(borrowed: Pair<String, Int>? = null): MdmRow =
        UpdateRow.target(request(), borrowed)

    private fun request(): UpdateRequest = UpdateRequest(
        versionCode = VERSION_CODE,
        versionName = VERSION_NAME,
        signature = SIGNATURE,
        md5 = MD5,
        size = SIZE,
        timeoutMs = 120_000L,
    )

    private companion object {
        const val VERSION_CODE = 55
        const val VERSION_NAME = "1.6.0"
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
        const val SIZE = 12_345_678L
    }
}
