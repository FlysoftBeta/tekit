package app.tekit.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileModelsTest {
    private val status = ProfileStatus(
        parentUserId = Endpoints.USER_ID,
        profileUserId = 10,
        managed = true,
        ownerKnown = true,
        owner = null,
        enabled = true,
        quietMode = false,
        initialized = true,
        running = true,
        unlocked = true,
        packageInstalled = true,
        installedVersionCode = 109,
        installedVersionName = "2.5.4",
        sourceDir = "/data/app/app.tekit-1/base.apk",
        canCreate = false,
        conflict = null,
    )

    @Test
    fun profileStatusRoundTripsWithEveryField() {
        val encoded = WireJson.json.encodeToString(ProfileStatus.serializer(), status)
        val decoded = WireJson.json.decodeFromString(ProfileStatus.serializer(), encoded)

        assertEquals(status, decoded)
        assertNull(decoded.conflict)
        assertNull(decoded.owner)
    }

    @Test
    fun profileStatusCarriesNullsExplicitly() {
        val encoded = WireJson.json.encodeToString(
            ProfileStatus.serializer(),
            status.copy(
                profileUserId = null,
                managed = false,
                packageInstalled = false,
                installedVersionCode = null,
                installedVersionName = null,
                sourceDir = null,
                canCreate = true,
            ),
        )

        assertTrue(encoded.contains("\"profileUserId\":null"))
        assertTrue(encoded.contains("\"installedVersionCode\":null"))
        assertTrue(encoded.contains("\"conflict\":null"))
    }

    @Test
    fun profileStatusRequiresEveryField() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                ProfileStatus.serializer(),
                """{"parentUserId":0,"profileUserId":null,"managed":false,"ownerKnown":true,""" +
                    """"owner":null,"enabled":false,"quietMode":false,"initialized":false,""" +
                    """"running":false,"unlocked":false,"packageInstalled":false,""" +
                    """"installedVersionCode":null,"installedVersionName":null,"sourceDir":null,""" +
                    """"canCreate":true}""",
            )
        }

        assertTrue("a missing conflict field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun profileStatusRejectsUnknownField() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                ProfileStatus.serializer(),
                """{"parentUserId":0,"profileUserId":null,"managed":false,"ownerKnown":true,""" +
                    """"owner":null,"enabled":false,"quietMode":false,"initialized":false,""" +
                    """"running":false,"unlocked":false,"packageInstalled":false,""" +
                    """"installedVersionCode":null,"installedVersionName":null,"sourceDir":null,""" +
                    """"canCreate":true,"conflict":null,"extra":true}""",
            )
        }

        assertTrue("an unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun ensureAndInstallSelfDtosRoundTrip() {
        val ensure = ProfileEnsureResult(created = true, status = status)
        val params = ProfileEnsureParams(name = "Work", timeoutMs = 30_000)
        val installParams = ProfileInstallSelfParams(profileUserId = 10, timeoutMs = 120_000)
        val installed = InstalledPackage(
            packageName = Endpoints.APP_PACKAGE,
            versionCode = 109,
            versionName = "2.5.4",
            sourceDir = "/data/app/app.tekit-1/base.apk",
        )

        assertEquals(
            ensure,
            WireJson.json.decodeFromString(
                ProfileEnsureResult.serializer(),
                WireJson.json.encodeToString(ProfileEnsureResult.serializer(), ensure),
            ),
        )
        assertEquals(
            params,
            WireJson.json.decodeFromString(
                ProfileEnsureParams.serializer(),
                WireJson.json.encodeToString(ProfileEnsureParams.serializer(), params),
            ),
        )
        assertEquals(
            installParams,
            WireJson.json.decodeFromString(
                ProfileInstallSelfParams.serializer(),
                WireJson.json.encodeToString(ProfileInstallSelfParams.serializer(), installParams),
            ),
        )
        assertEquals(
            installed,
            WireJson.json.decodeFromString(
                InstalledPackage.serializer(),
                WireJson.json.encodeToString(InstalledPackage.serializer(), installed),
            ),
        )
    }

    @Test
    fun activateParamsRoundTrip() {
        val params = ProfileActivateParams(profileUserId = 10)

        assertEquals(
            params,
            WireJson.json.decodeFromString(
                ProfileActivateParams.serializer(),
                WireJson.json.encodeToString(ProfileActivateParams.serializer(), params),
            ),
        )
    }

    @Test
    fun profileMethodsHaveTheirWireNames() {
        assertEquals("profile.status", Methods.ProfileStatus.name)
        assertEquals("profile.ensure", Methods.ProfileEnsure.name)
        assertEquals("profile.installSelf", Methods.ProfileInstallSelf.name)
        assertEquals("profile.activate", Methods.ProfileActivate.name)
    }
}
