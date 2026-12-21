package app.tekit.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListTest {
    @Test
    fun appListPayloadRoundTripsWithKeepPackages() {
        val payload = AppListPayload(
            dataList = listOf(entry("com.example.one"), entry("com.example.two", versionCode = 9)),
            keepPackages = listOf("com.example.kept"),
        )

        val text = WireJson.json.encodeToString(AppListPayload.serializer(), payload)
        val decoded = WireJson.json.decodeFromString(AppListPayload.serializer(), text)

        assertEquals(payload, decoded)
        assertTrue(text, text.contains(""""keepPackages":["com.example.kept"]"""))
        assertTrue("the payload still carries a scope", !text.contains(""""scope""""))
        assertEquals(9, decoded.dataList[1].versionCode)
    }

    @Test
    fun appListPayloadRejectsUnknownFields() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                AppListPayload.serializer(),
                """{"dataList":[],"keepPackages":[],"extra":true}""",
            )
        }

        assertTrue("unknown payload field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun appListEntryRejectsUnknownFields() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                AppListPayload.serializer(),
                """{"dataList":[${entryJson()}],"keepPackages":[]}""",
            )
        }

        assertTrue("unknown entry field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun appListPayloadRequiresEveryField() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                AppListPayload.serializer(),
                """{"dataList":[]}""",
            )
        }

        assertTrue("a missing keepPackages was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun appListPlanDecodesStrictly() {
        val encoded = encodeJson(
            Methods.SystemdAppListPlan.result,
            AppListPlan(
                synced = 1,
                entries = listOf(
                    AppListPlanEntry(
                        packageName = "com.example.one",
                        change = AppListChange.UPDATE,
                        name = "One",
                        current = AppListVersion("One", 1),
                        incoming = AppListVersion("One", 2),
                        fields = listOf(AppListFieldChange(AppListField.VERSION_CODE, "1", "2")),
                    ),
                ),
            ),
        )

        val decoded = Methods.SystemdAppListPlan.decodeResult(encoded)

        assertEquals(1, decoded.synced)
        assertEquals(AppListChange.UPDATE, decoded.entries.single().change)
        assertEquals(
            listOf(AppListFieldChange(AppListField.VERSION_CODE, "1", "2")),
            decoded.entries.single().fields,
        )
    }

    @Test
    fun appListApplyDecodesSelectedChanges() {
        val encoded = encodeJson(
            Methods.SystemdAppListApply.params,
            AppListApply(
                listOf(
                    AppListChangeKey("com.example.one", AppListChange.INSERT),
                    AppListChangeKey("com.example.old", AppListChange.DELETE),
                ),
            ),
        )

        val decoded = Methods.SystemdAppListApply.decodeParams(encoded)

        assertEquals(
            listOf(
                AppListChangeKey("com.example.one", AppListChange.INSERT),
                AppListChangeKey("com.example.old", AppListChange.DELETE),
            ),
            decoded.selected,
        )
    }

    @Test
    fun appListApplyParamsAreRequired() {
        val failure = assertThrows(RpcException::class.java) {
            Methods.SystemdAppListApply.decodeParams(JsonObject(emptyMap()))
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun appListMethodsUseTheMdmNamesAndUnitPlanParams() {
        assertEquals("mdm.appListPlan", Methods.SystemdAppListPlan.name)
        assertEquals("mdm.appListApply", Methods.SystemdAppListApply.name)
        assertEquals(Unit, Methods.SystemdAppListPlan.decodeParams(JsonObject(emptyMap())))
    }

    @Test
    fun methodTableHasNoProfileLifecycleMethods() {
        val getters = Methods::class.java.declaredMethods.map { it.name }

        for (removed in listOf("getProfileStatus", "getProfileEnsure", "getProfileInstallSelf")) {
            assertTrue("$removed is still exposed", removed !in getters)
        }
    }

    @Test
    fun methodTableKeepsTheExistingNames() {
        val names = listOf<Method<*, *>>(
            Methods.SystemHello,
            Methods.SystemStatus,
            Methods.SystemPermissions,
            Methods.SystemRepair,
            Methods.SystemPolicy,
            Methods.SystemStartActivity,
            Methods.SystemReboot,
            Methods.SystemStop,
            Methods.SystemRestart,
            Methods.DisplayBaseline,
            Methods.DisplayTry,
            Methods.DisplayConfirm,
            Methods.DisplayCancel,
            Methods.IflyLogin,
            Methods.PackageVersions,
            Methods.MdmApps,
            Methods.MdmRowWrite,
            Methods.MdmRowDelete,
            Methods.MdmInstall,
            Methods.MdmUninstall,
            Methods.ProfileInstall,
            Methods.SystemdAppListPlan,
            Methods.SystemdAppListApply,
            Methods.UpdateInstall,
            Methods.CompanionInstalled,
            Methods.CompanionSetup,
            Methods.CompanionRemove,
            Methods.ManagedProfileDelete,
        ).map { it.name }

        assertEquals(
            listOf(
                "system.hello",
                "system.status",
                "system.permissions",
                "system.repair",
                "system.policy",
                "system.startActivity",
                "system.reboot",
                "system.stop",
                "system.restart",
                "display.baseline",
                "display.try",
                "display.confirm",
                "display.cancel",
                "ifly.login",
                "packages.versions",
                "mdm.apps",
                "mdm.rowWrite",
                "mdm.rowDelete",
                "mdm.install",
                "mdm.uninstall",
                "profile.install",
                "mdm.appListPlan",
                "mdm.appListApply",
                "update.install",
                "companion.installed",
                "companion.setup",
                "companion.remove",
                "managedProfile.delete",
            ),
            names,
        )
    }

    private fun entry(packageName: String, versionCode: Int = 1): AppListEntry = AppListEntry(
        appId = 42L,
        name = "Example",
        iconUrl = "https://example.test/icon.png",
        packageName = packageName,
        downloadUrl = "https://example.test/$packageName.apk",
        signature = "fedcba9876543210fedcba9876543210",
        md5 = "0123456789abcdef0123456789abcdef",
        size = 1_024L,
        versionCode = versionCode,
        versionName = "1.$versionCode",
        rating = 4.5,
        source = 2,
    )

    private fun entryJson(): String =
        """{"appId":42,"name":"Example","iconUrl":"https://example.test/icon.png",""" +
            """"packageName":"com.example.one","downloadUrl":"https://example.test/app.apk",""" +
            """"signature":"fedcba9876543210fedcba9876543210",""" +
            """"md5":"0123456789abcdef0123456789abcdef","size":1024,"versionCode":1,""" +
            """"versionName":"1.0","rating":4.5,"source":2,"extra":true}"""
}
