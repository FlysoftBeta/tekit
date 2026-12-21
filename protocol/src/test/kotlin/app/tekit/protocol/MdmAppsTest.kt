package app.tekit.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MdmAppsTest {
    @Test
    fun packageVersionsRetainExplicitAbsenceWithoutACatalogueRow() {
        val query = PackageVersionsParams(listOf("com.example.present", "com.example.absent"))
        val request = WireJson.json.encodeToJsonElement(PackageVersionsParams.serializer(), query)
        assertEquals(query, Methods.PackageVersions.decodeParams(request))
        val reply = PackageVersions(
            mapOf(
                "com.example.present" to InstalledPackageVersion(4_294_967_410L, "1.3"),
                "com.example.absent" to null,
            ),
        )
        val text = WireJson.json.encodeToString(Methods.PackageVersions.result, reply)
        assertEquals(reply, WireJson.json.decodeFromString(Methods.PackageVersions.result, text))
    }

    @Test
    fun catalogueRoundTripsWithInstalledFacts() {
        val value = MdmApps(
            apps = listOf(
                MdmApp(row = row("com.example.one"), installedVersionCode = 4_294_967_410L, installedVersionName = "1.3"),
                MdmApp(row = row("com.example.two")),
            ),
        )

        val text = WireJson.json.encodeToString(MdmApps.serializer(), value)
        val decoded = WireJson.json.decodeFromString(MdmApps.serializer(), text)

        assertEquals(value, decoded)
        assertEquals(4_294_967_410L, decoded.apps[0].installedVersionCode)
        assertNull(decoded.apps[1].installedVersionCode)
        assertTrue("the catalogue list is truncated", !decoded.truncated)
    }

    @Test
    fun installParamsCarryOnlyTheTargetPackage() {
        val params = MdmInstallParams(
            packageName = "com.example.one",
            versionCode = 12,
            files = listOf(
                InstallFile(size = 4_096, md5 = "0123456789abcdef0123456789abcdef"),
                InstallFile(size = 512, md5 = "fedcba9876543210fedcba9876543210"),
            ),
            timeoutMs = 300_000,
        )

        val text = WireJson.json.encodeToString(MdmInstallParams.serializer(), params)
        val decoded = Methods.MdmInstall.decodeParams(
            WireJson.json.parseToJsonElement(text),
        )

        assertEquals(params, decoded)
        assertTrue("install params mention a row", !text.contains(""""row""""))
    }

    @Test
    fun installResultReportsTheInstalledVersion() {
        val encoded = encodeJson(
            Methods.MdmInstall.result,
            MdmInstalled(packageName = "com.example.one", versionCode = 4_294_967_410L, versionName = "1.13"),
        )

        val decoded = Methods.MdmInstall.decodeResult(encoded)

        assertEquals(4_294_967_410L, decoded.versionCode)
        assertEquals("1.13", decoded.versionName)
    }

    @Test
    fun rowWriteAndDeleteUseTheCatalogueNames() {
        assertEquals("mdm.rowWrite", Methods.MdmRowWrite.name)
        assertEquals("mdm.rowDelete", Methods.MdmRowDelete.name)
        assertEquals("mdm.apps", Methods.MdmApps.name)
    }

    @Test
    fun rowWriteRequiresTheWholeRow() {
        val failure = assertThrows(RpcException::class.java) {
            Methods.MdmRowWrite.decodeParams(
                WireJson.json.parseToJsonElement("""{"packageName":"com.example.one"}"""),
            )
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun catalogueRejectsUnknownEntryFields() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                MdmApps.serializer(),
                """{"apps":[{"row":${rowJson()},"installed":true}],"truncated":false}""",
            )
        }

        assertTrue("unknown catalogue field was accepted", result.exceptionOrNull() is SerializationException)
    }

    private fun row(packageName: String): MdmRow = MdmRow(
        appId = 7L,
        name = "Example",
        iconUrl = "https://example.test/icon.png",
        packageName = packageName,
        downloadUrl = "https://example.test/$packageName.apk",
        type = 1,
        size = 2_048L,
        versionCode = 3,
        versionName = "1.3",
        signature = "fedcba9876543210fedcba9876543210",
        md5 = "0123456789abcdef0123456789abcdef",
        rating = 4.5f,
    )

    private fun rowJson(): String =
        """{"appId":7,"name":"Example","iconUrl":"https://example.test/icon.png",""" +
            """"packageName":"com.example.one","downloadUrl":"https://example.test/app.apk",""" +
            """"type":1,"size":2048,"versionCode":3,"versionName":"1.3",""" +
            """"signature":"fedcba9876543210fedcba9876543210",""" +
            """"md5":"0123456789abcdef0123456789abcdef","rating":4.5}"""
}
