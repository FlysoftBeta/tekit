package app.tekit.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test
    fun devicePolicyRejectsUnknownField() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"vpnEnabled":true,"autoActivation":true,"alwaysRunApps":[],"assistantEnabled":true,"extra":true}""",
            )
        }

        assertTrue("unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun devicePolicyCarriesVpnEnabled() {
        val policy = decodeDevicePolicy(
            """{"usbDebugging":true,"allowDocumentsUi":false,"allowBluetooth":true,""" +
                """"vpnEnabled":false,"autoActivation":false,"alwaysRunApps":["com.example.app"],"assistantEnabled":false}""",
        )

        assertTrue(policy.usbDebugging)
        assertFalse(policy.vpnEnabled)
        assertFalse(policy.autoActivation)
        assertFalse(policy.assistantEnabled)
        assertEquals(listOf("com.example.app"), policy.alwaysRunApps)
    }

    @Test
    fun devicePolicyRequiresVpnEnabled() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"autoActivation":true,"alwaysRunApps":[]}""",
            )
        }

        assertTrue("a missing vpnEnabled was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun devicePolicyRequiresAutoActivation() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"vpnEnabled":true,"alwaysRunApps":[],"assistantEnabled":true}""",
            )
        }

        assertTrue(
            "a missing autoActivation was accepted",
            result.exceptionOrNull() is SerializationException,
        )
    }

    @Test
    fun devicePolicyRequiresAssistantEnabled() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"vpnEnabled":true,"autoActivation":true,"alwaysRunApps":[]}""",
            )
        }

        assertTrue(
            "a missing assistantEnabled was accepted",
            result.exceptionOrNull() is SerializationException,
        )
    }

    @Test
    fun devicePolicyRoundTripsAutoActivation() {
        val policy = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = true,
            allowBluetooth = false,
            vpnEnabled = true,
            autoActivation = false,
            alwaysRunApps = listOf("com.example.app"),
            assistantEnabled = true,
        )

        val text = WireJson.json.encodeToString(DevicePolicy.serializer(), policy)

        assertTrue(text, text.contains(""""autoActivation":false"""))
        assertEquals(policy, decodeDevicePolicy(text))
    }

    @Test
    fun permissionSnapshotRequiresEveryField() {
        val result = runCatching { decodePermissionSnapshot("""{"accessibility":true}""") }

        assertTrue("missing fields were accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun permissionSnapshotRejectsUnknownField() {
        val result = runCatching {
            decodePermissionSnapshot(
                """{"accessibility":false,"vpnAppOp":false,"alwaysOnVpn":false,"lockdown":false,""" +
                    """"extra":true}""",
            )
        }

        assertTrue("unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun vpnRestoreResultCarriesTheFailedItems() {
        val result = WireJson.json.decodeFromString(
            VpnRestoreResult.serializer(),
            """{"failures":[{"error":{"code":"permission_denied","message":"refused"}}]}""",
        )

        val failure = result.failures.single()
        assertEquals(ErrorCode.PERMISSION_DENIED, failure.error.code)
        assertEquals("refused", failure.error.message)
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
