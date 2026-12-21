package app.tekit.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test
    fun companionSetupRequiresAnExplicitInstallationObservationConsistentWithSuccess() {
        for (reply in listOf(
            """{"failures":[]}""",
            """{"failures":[],"installationConfirmed":false}""",
        )) {
            val error = assertThrows(RpcException::class.java) {
                Methods.CompanionSetup.decodeResult(WireJson.json.parseToJsonElement(reply))
            }
            assertEquals(ErrorCode.PROTOCOL, error.code)
        }
    }

    @Test
    fun devicePolicyRejectsUnknownField() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"autoActivation":true,"alwaysRunApps":[],"extra":true}""",
            )
        }

        assertTrue("unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun devicePolicyCarriesAutoActivation() {
        val policy = decodeDevicePolicy(
            """{"usbDebugging":true,"allowDocumentsUi":false,"allowBluetooth":true,""" +
                """"autoActivation":false,"alwaysRunApps":["com.example.app"]}""",
        )

        assertTrue(policy.usbDebugging)
        assertFalse(policy.autoActivation)
        assertEquals(listOf("com.example.app"), policy.alwaysRunApps)
    }

    @Test
    fun devicePolicyRequiresAutoActivation() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"alwaysRunApps":[]}""",
            )
        }

        assertTrue(
            "a missing autoActivation was accepted",
            result.exceptionOrNull() is SerializationException,
        )
    }

    @Test
    fun devicePolicyRoundTripsAutoActivation() {
        val policy = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = true,
            allowBluetooth = false,
            autoActivation = false,
            alwaysRunApps = listOf("com.example.app"),
        )

        val text = WireJson.json.encodeToString(DevicePolicy.serializer(), policy)

        assertTrue(text, text.contains(""""autoActivation":false"""))
        assertEquals(policy, decodeDevicePolicy(text))
    }

    @Test
    fun permissionSnapshotReportsOnlyAccessibility() {
        for (enabled in listOf(false, true)) {
            val snapshot = PermissionSnapshot(accessibility = enabled)
            val text = WireJson.json.encodeToString(PermissionSnapshot.serializer(), snapshot)
            assertEquals("""{"accessibility":$enabled}""", text)
            assertEquals(snapshot, decodePermissionSnapshot(text))
        }
    }

    @Test
    fun permissionSnapshotRequiresAccessibility() {
        val result = runCatching { decodePermissionSnapshot("{}") }

        assertTrue("missing fields were accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun permissionSnapshotRejectsUnrelatedFields() {
        for (field in listOf("vpnAppOp", "alwaysOnVpn", "lockdown", "extra")) {
            val result = runCatching {
                decodePermissionSnapshot("""{"accessibility":false,"$field":true}""")
            }
            assertTrue("accepted $field", result.exceptionOrNull() is SerializationException)
        }
    }

    @Test
    fun daemonStatusHasNoSelfRegisteredFlag() {
        val status = DaemonStatus(
            pid = 2,
            uid = 3,
            state = DaemonState.SERVING,
            daemonVersion = "3.0.0",
            appUid = 5,
            appConnected = true,
            cgroupDetached = false,
            lastError = null,
        )

        val json = WireJson.json.encodeToString(DaemonStatus.serializer(), status)

        assertFalse(json.contains("selfRegistered"))
        assertEquals(status, WireJson.json.decodeFromString(DaemonStatus.serializer(), json))
    }

    @Test
    fun mdmRowKeepsAppIdLongAndRatingFloat() {
        val row = WireJson.json.decodeFromString(
            MdmRow.serializer(),
            """{"appId":1922656,"name":"tekit","packageName":"app.tekit",""" +
                """"downloadUrl":"https://example.test/tekit.apk","type":0,"size":1024,""" +
                """"versionCode":55,"versionName":"2.0.0","signature":"00ff","md5":"00ee","rating":5.0}""",
        )

        assertEquals(1922656L, row.appId)
        assertEquals(5.0f, row.rating, 0.0f)
        assertNull(row.iconUrl)
    }

    private fun decodeDevicePolicy(text: String): DevicePolicy =
        WireJson.json.decodeFromString(DevicePolicy.serializer(), text)

    private fun decodePermissionSnapshot(text: String): PermissionSnapshot =
        WireJson.json.decodeFromString(PermissionSnapshot.serializer(), text)
}
