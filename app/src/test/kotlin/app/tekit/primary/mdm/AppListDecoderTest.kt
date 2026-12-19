package app.tekit.primary.mdm

import app.tekit.protocol.AppListEntry
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListDecoderTest {
    @Test
    fun aListWithTheContractFieldNamesIsNormalised() {
        val text = """
            {"code":0,"list":[
              {
                "appId":123,
                "name":"One",
                "icon":"https://cdn.example/1.png",
                "packageName":"com.example.one",
                "downloadUrl":"https://cdn.example/1.apk",
                "appSignature":"${SIGNATURE_UPPER}",
                "md5":"${MD5_UPPER}",
                "size":1234,
                "versionCode":7,
                "versionName":"1.0",
                "rating":4.5,
                "type":2
              }
            ]}
        """.trimIndent()

        val decoded = AppListDecoder.decode(text, MODEL, GRANT)

        assertEquals(0, decoded.dropped)
        assertEquals(
            AppListEntry(
                appId = 123L,
                name = "One",
                iconUrl = "https://cdn.example/1.png",
                packageName = "com.example.one",
                downloadUrl = "https://cdn.example/1.apk",
                signature = SIGNATURE,
                md5 = MD5,
                size = 1234L,
                versionCode = 7,
                versionName = "1.0",
                rating = 4.5,
                source = 2,
            ),
            decoded.entries.single(),
        )
    }

    @Test
    fun dataListAndTheOlderSdkAliasesAreAccepted() {
        val text = """
            {"dataList":[
              {
                "appVersionId":9007199254740993,
                "appName":"Legacy",
                "package_name":"com.example.legacy",
                "appUrl":"https://cdn.example/legacy.apk",
                "apkSign":"$SIGNATURE",
                "md5":"$MD5",
                "size":"2048",
                "maxVersion":"9",
                "versionName":"2.0",
                "score":"4",
                "type":"3"
              }
            ]}
        """.trimIndent()

        val entry = AppListDecoder.decode(text, MODEL, GRANT).entries.single()

        assertEquals(9007199254740993L, entry.appId)
        assertEquals("Legacy", entry.name)
        assertEquals("com.example.legacy", entry.packageName)
        assertEquals("https://cdn.example/legacy.apk", entry.downloadUrl)
        assertEquals(SIGNATURE, entry.signature)
        assertEquals(2048L, entry.size)
        assertEquals(9, entry.versionCode)
        assertEquals(4.0, entry.rating, 0.0)
        assertEquals(3, entry.source)
    }

    @Test
    fun onlyElementsWithoutAUsablePackageAreDropped() {
        val text = """
            {"list":[
              $VALID_ONE,
              {"packageName":""},
              {"name":"no package"},
              $VALID_ONE,
              {"packageName":"com.example/bad"},
              42
            ]}
        """.trimIndent()

        val decoded = AppListDecoder.decode(text, MODEL, GRANT)

        assertEquals(listOf("com.example.one"), decoded.entries.map { it.packageName })
        assertEquals(2, decoded.emptyPackages)
        assertEquals(1, decoded.duplicates)
        assertEquals(2, decoded.invalid)
        assertEquals(5, decoded.dropped)
    }

    @Test
    fun missingFieldsUseTheirDefaults() {
        val text = """
            {"list":[
              {"packageName":"com.example.min"}
            ]}
        """.trimIndent()

        val entry = AppListDecoder.decode(text, MODEL, GRANT).entries.single()

        assertEquals(0L, entry.appId)
        assertEquals("com.example.min", entry.name)
        assertEquals("", entry.iconUrl)
        assertEquals("", entry.downloadUrl)
        assertEquals("", entry.signature)
        assertEquals("", entry.md5)
        assertEquals(0, entry.versionCode)
        assertEquals("", entry.versionName)
        assertEquals(0L, entry.size)
        assertEquals(0.0, entry.rating, 0.0)
        assertEquals(0, entry.source)
    }

    @Test
    fun fieldsAreCopiedWithoutRangeOrFormatChecks() {
        val text = """
            {"list":[
              {"packageName":"com.kingsoft.moffice_pro","type":1,"maxVersion":"399","md5":"zz",
               "apkSign":"552EBAE6","size":-1,"versionCode":-3}
            ]}
        """.trimIndent()

        val entry = AppListDecoder.decode(text, MODEL, GRANT).entries.single()

        assertEquals("zz", entry.md5)
        assertEquals("552ebae6", entry.signature)
        assertEquals(-1L, entry.size)
        assertEquals(-3, entry.versionCode)
        assertEquals(1, entry.source)
    }

    @Test
    fun aDataObjectAndABareArrayAreAccepted() {
        val nested = AppListDecoder.decode("""{"data":{"dataList":[$VALID_ONE]}}""", MODEL, GRANT)
        val bare = AppListDecoder.decode("""[$VALID_ONE]""", MODEL, GRANT)

        assertEquals("com.example.one", nested.entries.single().packageName)
        assertEquals("com.example.one", bare.entries.single().packageName)
    }

    @Test
    fun aResponseWithoutAListIsAProtocolError() {
        val noList = assertThrows(RpcException::class.java) {
            AppListDecoder.decode("""{"code":0,"message":"ok"}""", MODEL, GRANT)
        }
        val allInvalid = assertThrows(RpcException::class.java) {
            AppListDecoder.decode("""{"list":[{"packageName":""}]}""", MODEL, GRANT)
        }

        assertEquals(ErrorCode.PROTOCOL, noList.code)
        assertEquals(ErrorCode.PROTOCOL, allInvalid.code)
        assertTrue(allInvalid.message.orEmpty().contains("没有可用条目"))
    }

    @Test
    fun onlyElementsForTheDeviceModelAreKept() {
        fun element(name: String, models: String, versionCode: Int = 1) =
            """{"packageName":"$name","versionCode":$versionCode,"md5":"$MD5",""" +
                """"signature":"$SIGNATURE","devModels":$models}"""
        val text = listOf(
            element("com.example.array", """["OTHER","${MODEL.lowercase()}"]"""),
            element("com.example.any", "[]"),
            element("com.example.none", "null"),
            element("com.example.other", """["OTHER"]"""),
            element("com.example.prefix", """["$MODEL-PRO"]"""),
            element("com.example.perModel", """["OTHER"]""", versionCode = 1),
            element("com.example.perModel", """["$MODEL"]""", versionCode = 2),
        ).joinToString(separator = ",", prefix = """{"list":[""", postfix = "]}")

        val decoded = AppListDecoder.decode(text, MODEL, GRANT)

        assertEquals(
            listOf("array", "any", "none", "perModel"),
            decoded.entries.map { it.packageName.removePrefix("com.example.") },
        )
        assertEquals(2, decoded.entries.last().versionCode)
        assertEquals(3, decoded.unsupported)
        assertEquals(3, decoded.dropped)
    }

    @Test
    fun onlyElementsForTheProductLineAreKept() {
        fun element(name: String, products: String) =
            """{"packageName":"com.example.$name","proIds":$products}"""
        val text = listOf(
            element("listed", """["p_other","$GRANT"]"""),
            element("any", "[]"),
            element("none", "null"),
            element("other", """["p_other"]"""),
            element("case", """["${GRANT.uppercase()}"]"""),
        ).joinToString(separator = ",", prefix = """{"list":[""", postfix = "]}")

        val decoded = AppListDecoder.decode(text, MODEL, GRANT)

        assertEquals(
            listOf("listed", "any", "none"),
            decoded.entries.map { it.packageName.removePrefix("com.example.") },
        )
        assertEquals(2, decoded.otherProduct)
        assertEquals(2, decoded.dropped)
    }

    private companion object {
        const val MODEL = "TEST-A1"
        const val GRANT = "p_test"
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val MD5_UPPER = "0123456789ABCDEF0123456789ABCDEF"
        const val SIGNATURE = "abcdef0123456789abcdef0123456789"
        const val SIGNATURE_UPPER = "ABCDEF0123456789ABCDEF0123456789"
        const val VALID_ONE =
            """{"packageName":"com.example.one","versionCode":1,"md5":"$MD5",""" +
                """"signature":"$SIGNATURE"}"""
    }
}
