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
import org.junit.Assert.assertFalse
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
                        logCollect =
                            LogCollectConfig(
                                enabled = true,
                                keywords = listOf("keyword"),
                                windows = mapOf("BOOT" to LogWindow(null, 100)),
                                bufferMegabytes = 16,
                            ),
                    ),
                managedApps = listOf("com.example.managed"),
                mdmScope = listOf("com.example.managed", "com.example.scope"),
                installClaims = listOf(InstallClaim("com.example.claim", 12, 1234L)),
                mdmDisguises =
                    mapOf(
                        "app.tekit" to
                            MdmDisguiseAssignment(
                                targetPackage = "com.example.camouflage",
                                name = "Camouflage",
                                iconUrl = "https://example.test/icon.png",
                            ),
                    ),
                mdmDisguisePending = listOf("app.tekit"),
                blockedSystemApps = listOf("com.example.blocked"),
                display =
                    DisplayState(
                        baseDensity = 420,
                        targetDensity = 440,
                        trial = DisplayTrialState(440, 99L),
                    ),
                update = UpdateState(UpdatePhase.INSTALLING, 56, "abc", 77L),
                logFilter = LogFilter(setOf(LogSource.DMESG), setOf(LogLevel.ERROR), listOf("key")),
                notHydrated = true,
            )

        assertEquals(state, AppStateCodec.decode(AppStateCodec.encode(state)))
    }

    @Test
    fun encodeWritesDefaultsAndExplicitNulls() {
        val text = AppStateCodec.encode(AppState())

        assertTrue(text.contains("\"version\":6"))
        assertTrue(text.contains("\"notHydrated\":false"))
        assertFalse(text.contains("\"vpnWanted\""))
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
        val text = record().with("version", JsonPrimitive(AppStateCodec.CURRENT_VERSION + 1)).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { AppStateCodec.decode(text) }

        assertTrue(error.message!!.contains("newer than the supported ${AppStateCodec.CURRENT_VERSION}"))
    }

    @Test
    fun versionOneIsUpgraded() {
        val state = AppStateCodec.decode(
            """{"version":1,"vpnWanted":false,"config":{"usbDebugging":true,"logCollect":{"enabled":true,
            "keywords":["key"],"presets":["CRASH"],"postTriggerSeconds":30,"retentionDays":7}}}""",
        )

        assertEquals(
            AppState(
                config = AppConfig(
                    usbDebugging = true,
                    logCollect = LogCollectConfig(
                        enabled = true,
                        keywords = listOf("key"),
                        presets = listOf("CRASH"),
                    ),
                ),
            ),
            state,
        )
    }

    @Test
    fun versionThreeIsUpgradedWithNotHydratedFalse() {
        val text =
            record()
                .with("version", JsonPrimitive(3))
                .without("notHydrated")
                .toString()

        val state = AppStateCodec.decode(text)

        assertEquals(AppState(), state)
    }

    @Test
    fun versionThreeRecordWithNotHydratedIsResetToFalse() {
        val text =
            record()
                .with("version", JsonPrimitive(3))
                .with("notHydrated", JsonPrimitive(true))
                .toString()

        val state = AppStateCodec.decode(text)

        assertEquals(false, state.notHydrated)
    }

    @Test
    fun malformedJsonIsRejected() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                AppStateCodec.decode("""{"version":1,"config":""")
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
