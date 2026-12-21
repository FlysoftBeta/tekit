package app.tekit.state

import app.tekit.logs.LogFilter
import app.tekit.logs.LogLevel
import app.tekit.logs.LogSource
import app.tekit.protocol.UpdatePhase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateCodecTest {
    @Test
    fun defaultsRoundTrip() {
        val state = AppState()

        assertEquals(state, AppStateCodec.decode(AppStateCodec.encode(state)))
    }

    @Test
    fun populatedStateRoundTrips() {
        val state =
            AppState(
                config =
                    AppConfig(
                        autoActivation = false,
                        logCollect =
                            LogCollectConfig(
                                enabled = true,
                                keywords = listOf("keyword"),
                                windows = mapOf("BOOT" to LogWindow(null, 100)),
                                bufferMegabytes = 16,
                            ),
                    ),
                vpnWanted = false,
                managedApps = listOf("com.example.managed"),
                mdmScope = listOf("com.example.managed", "com.example.scope"),
                installClaims = listOf(InstallClaim("com.example.claim", 12, 1234L)),
                appListBlocklist = listOf("com.example.blocked"),
                display =
                    DisplayState(
                        baseDensity = 420,
                        targetDensity = 440,
                        trial = DisplayTrialState(440, 99L),
                    ),
                update = UpdateState(
                    phase = UpdatePhase.INSTALLING,
                    targetVersionCode = 110,
                    targetMd5 = "900150983cd24fb0d6963f7d28e17f72",
                    startedAt = 77L,
                    targetProductVersion = "3.9.2",
                ),
                logFilter = LogFilter(setOf(LogSource.DMESG), setOf(LogLevel.ERROR), listOf("key")),
                companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY,
                installerConfigPending = true,
            )

        assertEquals(state, AppStateCodec.decode(AppStateCodec.encode(state)))
    }

    @Test
    fun encodeWritesDefaultsAndExplicitNulls() {
        val text = AppStateCodec.encode(AppState())

        assertTrue(text.contains("\"version\":3"))
        assertTrue(text.contains("\"companionSetupIntent\":\"DONE\""))
        assertTrue(text.contains("\"installerConfigPending\":false"))
        assertTrue(text.contains("\"vpnWanted\":true"))
        assertTrue(text.contains("\"autoActivation\":true"))
        assertTrue(text.contains("\"blockTelemetry\":true"))
        assertTrue(text.contains("\"trial\":null"))
        assertTrue(text.contains("\"phase\":\"IDLE\""))
    }

    @Test
    fun unknownFieldIsRejected() {
        val text = record().with("unexpected", JsonPrimitive(true)).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("unexpected"))
    }

    @Test
    fun unknownNestedFieldIsRejected() {
        val config =
            record().getValue("config").jsonObject.with("unexpected", JsonPrimitive(true))
        val text = record().with("config", config).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("unexpected"))
    }

    @Test
    fun missingVersionIsRejected() {
        val text = record().without("version").toString()

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("no version"))
    }

    @Test
    fun versionZeroWithoutUpgradeIsRejected() {
        val text = record().with("version", JsonPrimitive(0)).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("no upgrade from version 0"))
    }

    @Test
    fun newerVersionIsRejected() {
        val text = record().with("version", JsonPrimitive(4)).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("newer than the supported 3"))
    }

    @Test
    fun versionOneWithoutUpgradeIsRejected() {
        val text = """{"version":1,"config":{"logCollect":{"postTriggerSeconds":30,"retentionDays":7}}}"""

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("no upgrade from version 1"))
    }

    @Test
    fun versionTwoWithoutUpgradeIsRejected() {
        val text = """{"version":2,"vpnWanted":false,"config":{"usbDebugging":true}}"""

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("no upgrade from version 2"))
    }

    @Test
    fun missingIntentFieldDecodesAsDone() {
        val record =
            Json.parseToJsonElement(
                AppStateCodec.encode(AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)),
            ).jsonObject
        val text = JsonObject(record - "companionSetupIntent").toString()

        assertEquals(CompanionSetupIntent.DONE, AppStateCodec.decode(text).companionSetupIntent)
    }

    @Test
    fun missingInstallerConfigPendingFieldDecodesAsSettled() {
        val text = record().without("installerConfigPending").toString()

        assertEquals(AppState(), AppStateCodec.decode(text))
    }

    @Test
    fun anUpdateRecordWithoutAProductVersionDecodesWithAnEmptyTarget() {
        val update = UpdateState(UpdatePhase.INSTALLING, 110, "900150983cd24fb0d6963f7d28e17f72", 77L)
        val record = Json.parseToJsonElement(AppStateCodec.encode(AppState(update = update))).jsonObject
        val previousUpdate = record.getValue("update").jsonObject.without("targetProductVersion")

        assertEquals(update, AppStateCodec.decode(record.with("update", previousUpdate).toString()).update)
    }

    @Test
    fun aStringCannotMakeAnExistingConfigurationEligibleForReplacement() {
        val text = record().with("installerConfigPending", JsonPrimitive("true")).toString()
        assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }
    }

    @Test
    fun legacyRemovedIntentIsRejectedByTheStrictCodec() {
        val text = record().with("companionSetupIntent", JsonPrimitive("REMOVED")).toString()

        val failure = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(failure.message.orEmpty().contains("REMOVED"))
    }

    @Test
    fun malformedJsonIsRejected() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                AppStateCodec.decode("""{"version":3,"config":""")
            }

        assertTrue(error.message!!.contains("malformed app state JSON"))
    }

    @Test
    fun nonIntegerVersionIsRejected() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                AppStateCodec.decode(record().with("version", JsonPrimitive("1")).toString())
            }

        assertTrue(error.message!!.contains("must be a number"))
    }

    private fun record(): JsonObject = Json.parseToJsonElement(AppStateCodec.encode(AppState())).jsonObject

    private fun JsonObject.with(key: String, value: JsonElement): JsonObject =
        JsonObject(this + (key to value))

    private fun JsonObject.without(key: String): JsonObject = JsonObject(this - key)
}
