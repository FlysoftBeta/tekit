package app.tekit.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test
    fun devicePolicyV2DistinguishesAnEmptyManagedListFromAnOmittedList() {
        val method = Methods.SystemPolicyV2
        val base = """{"policy":{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,"vpnEnabled":true,"alwaysRunApps":[]},"autoStopOemComponents":true}"""
        val legacy = method.decodeParams(WireJson.json.parseToJsonElement(base))
        assertNull(legacy.managedApps)
        assertEquals(base, encodeJson(method.params, legacy).toString())

        val scoped = legacy.copy(managedApps = emptyList())
        val encoded = encodeJson(method.params, scoped)
        assertEquals(scoped, method.decodeParams(encoded))
        assertEquals(base.dropLast(1) + ""","managedApps":[]}""", encoded.toString())
    }

    @Test
    fun actionKeyDehydrateKeepsTheStandardRequestShapeWhenAbsent() {
        val apps = listOf("com.example.app")
        val standard = """{"apps":["com.example.app"]}"""
        val actionKey = """{"apps":["com.example.app"],"fromActionKey":true}"""
        val serializer = DehydrateParams.serializer()
        assertEquals(DehydrateParams(apps), WireJson.json.decodeFromString(serializer, standard))
        assertEquals(standard, WireJson.json.encodeToString(serializer, DehydrateParams(apps)))
        assertEquals(
            DehydrateParams(apps, fromActionKey = true),
            WireJson.json.decodeFromString(serializer, actionKey),
        )
    }

    @Test
    fun actionKeyTeardownKeepsTheStandardRequestShapeWhenAbsent() {
        val plan = TeardownParams(listOf(TeardownStep.SYSTEM), emptyList(), emptyList())
        val standard = """{"steps":["system"],"managedApps":[],"mdmPackages":[]}"""
        val actionKey = """{"steps":["system"],"managedApps":[],"mdmPackages":[],"fromActionKey":true}"""
        val serializer = TeardownParams.serializer()
        assertEquals(plan, WireJson.json.decodeFromString(serializer, standard))
        assertEquals(standard, WireJson.json.encodeToString(serializer, plan))
        val keyPlan = plan.copy(fromActionKey = true)
        assertEquals(keyPlan, WireJson.json.decodeFromString(serializer, actionKey))
        assertEquals(actionKey, WireJson.json.encodeToString(serializer, keyPlan))
    }

    @Test
    fun devicePolicyRejectsUnknownField() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"vpnEnabled":true,"alwaysRunApps":[],"extra":true}""",
            )
        }

        assertTrue("unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun devicePolicyCarriesVpnEnabled() {
        val policy = decodeDevicePolicy(
            """{"usbDebugging":true,"allowDocumentsUi":false,"allowBluetooth":true,""" +
                """"vpnEnabled":false,"alwaysRunApps":["com.example.app"]}""",
        )

        assertTrue(policy.usbDebugging)
        assertFalse(policy.vpnEnabled)
        assertEquals(listOf("com.example.app"), policy.alwaysRunApps)
    }

    @Test
    fun devicePolicyRequiresVpnEnabled() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"alwaysRunApps":[]}""",
            )
        }

        assertTrue("a missing vpnEnabled was accepted", result.exceptionOrNull() is SerializationException)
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
