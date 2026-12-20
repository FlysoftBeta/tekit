package app.tekit.state

import app.tekit.state.InstallerAppConfig.decode
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallerAppConfigTest {
    @Test
    fun fullConfigDecodesThroughBase64() {
        val config =
            AppConfig(
                blockTelemetry = false,
                usbDebugging = true,
                allowBluetooth = true,
                alwaysRunApps = listOf("com.example.managed"),
                logCollect = LogCollectConfig(enabled = true, keywords = listOf("keyword", "域内应用")),
            )

        assertEquals(config, decode(encode(config)))
    }

    @Test
    fun partialConfigKeepsDefaults() {
        val config = decode(encodeRaw("""{"usbDebugging":true}"""))

        assertEquals(AppConfig(usbDebugging = true), config)
    }

    @Test
    fun logDurationFieldsAreRejected() {
        val raw = """{"logCollect":{"enabled":true,"postTriggerSeconds":30,"retentionDays":7}}"""

        val error = assertThrows(IllegalArgumentException::class.java) { decode(encodeRaw(raw)) }

        assertTrue(error.message!!.contains("postTriggerSeconds"))
    }

    @Test
    fun unknownFieldIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            decode(encodeRaw("""{"usbDebugging":true,"unexpected":1}"""))
        }

        assertTrue(error.message!!.contains("unexpected"))
    }

    @Test
    fun unknownNestedFieldIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            decode(encodeRaw("""{"logCollect":{"enabled":true,"unexpected":1}}"""))
        }

        assertTrue(error.message!!.contains("unexpected"))
    }

    @Test
    fun invalidBase64IsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            decode("not base64!!")
        }

        assertTrue(error.message!!.contains("Base64"))
    }

    @Test
    fun invalidCharactersInAnOtherwiseValidPayloadAreRejected() {
        val valid = encodeRaw("""{"autoActivation":false}""")
        for (invalid in listOf("!", " ", "\n", "_")) {
            val payload = valid.take(4) + invalid + valid.drop(4)
            val error = assertThrows(IllegalArgumentException::class.java) { decode(payload) }
            assertTrue(error.message!!.contains("Base64"))
        }
    }

    @Test
    fun malformedUtf8InsideAJsonStringIsRejected() {
        val raw = """{"logCollect":{"keywords":["value"]}}""".toByteArray()
        raw[raw.indexOf('v'.code.toByte())] = 0xff.toByte()
        val error = assertThrows(IllegalArgumentException::class.java) {
            decode(Base64.getEncoder().encodeToString(raw))
        }
        assertTrue(error.message!!.contains("UTF-8"))
    }

    @Test
    fun invalidJsonIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            decode(encodeRaw("{not json"))
        }

        assertTrue(error.message!!.contains("JSON"))
    }

    @Test
    fun aJsonArrayIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { decode(encodeRaw("[]")) }
    }

    @Test
    fun emptyPayloadIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { decode("") }
    }

    @Test
    fun appliesOnlyToAFreshInstallOnce() {
        assertTrue(InstallerAppConfig.shouldApply(stateExistedAtStart = false, alreadyApplied = false))
        assertFalse(InstallerAppConfig.shouldApply(stateExistedAtStart = true, alreadyApplied = false))
        assertFalse(InstallerAppConfig.shouldApply(stateExistedAtStart = false, alreadyApplied = true))
        assertFalse(InstallerAppConfig.shouldApply(stateExistedAtStart = true, alreadyApplied = true))
    }

    private fun encode(config: AppConfig): String =
        encodeRaw(AppStateCodec.json.encodeToString(AppConfig.serializer(), config))

    private fun encodeRaw(raw: String): String =
        Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
}
