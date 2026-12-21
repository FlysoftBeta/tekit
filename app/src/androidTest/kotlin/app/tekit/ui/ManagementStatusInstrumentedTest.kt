package app.tekit.ui

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.DockActivity
import app.tekit.EngineerModeActivationService
import app.tekit.MainActivity
import app.tekit.MainUserVpnActivity
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.UnlockState
import app.tekit.currentUserId
import app.tekit.dock.files.DockDocument
import app.tekit.dock.files.DockDocumentActivity
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.protocol.Endpoints
import app.tekit.sharing.CompanionConnectionActivity
import app.tekit.sharing.PrimaryConnectionActivity
import app.tekit.vpn.VpnProcessMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class ManagementStatusInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(45)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    @Before
    fun checkUnmanagedMainUser() {
        assumeFalse(InstrumentationRegistry.getArguments().containsKey("managedProfileUser"))
        assertEquals(Endpoints.USER_ID, currentUserId())
        val manager = checkNotNull(app.getSystemService(DevicePolicyManager::class.java))
        assertFalse(manager.isDeviceOwnerApp(app.packageName))
        assertFalse(manager.isProfileOwnerApp(app.packageName))
        assertFalse(manager.isAdminActive(ComponentName(app, PrimaryAdminReceiver::class.java)))
    }

    @Test
    fun unmanagedMainUserDoesNotStartCompanionRuntime() {
        val application = app.applicationContext as TekitApplication
        assertEquals(RuntimeRole.UNSUPPORTED, application.role)
        assertNull(application.companionRuntime)
        assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
    }

    @Test
    fun failedUnlockChecksBlockScreenActionsWithoutCrashingTheCaller() {
        for (unavailable in listOf(Context.USER_SERVICE, Context.KEYGUARD_SERVICE)) {
            val queries = mutableListOf<String>()
            val context = object : ContextWrapper(app) {
                override fun getSystemService(name: String): Any? {
                    queries.add(name)
                    if (name == unavailable) throw SecurityException("Service unavailable")
                    return super.getSystemService(name)
                }
            }
            assertFalse(UnlockState.isScreenUnlocked(context))
            assertTrue(unavailable in queries)
            if (unavailable == Context.USER_SERVICE) assertFalse(Context.KEYGUARD_SERVICE in queries)
        }
    }

    @Test
    fun unbindClearsTheServiceBeforeDestroyEvenIfReceiverCleanupFails() {
        // An unattached service cannot unregister a receiver. Exercise that failure without
        // enabling accessibility or starting a Companion runtime on the test device.
        val service = EngineerModeActivationService()
        val type = service.javaClass
        val instance = type.getDeclaredField("instance").apply { isAccessible = true }
        val registered = type.getDeclaredField("userPresentRegistered").apply { isAccessible = true }
        assertNull(EngineerModeActivationService.current())
        try {
            instance.set(null, service)
            registered.setBoolean(service, true)
            assertTrue(EngineerModeActivationService.isConnected())
            service.onUnbind(Intent())
            assertFalse(EngineerModeActivationService.isConnected())
            assertFalse(registered.getBoolean(service))

            val replacement = EngineerModeActivationService()
            instance.set(null, replacement)
            service.onDestroy()
            assertEquals(replacement, EngineerModeActivationService.current())
        } finally {
            instance.set(null, null)
        }
    }

    @Test
    fun accessibilityCanReconnectAfterInitializationFailure() {
        val service = EngineerModeActivationService()
        val type = service.javaClass
        val instance = type.getDeclaredField("instance").apply { isAccessible = true }
        val registered = type.getDeclaredField("userPresentRegistered").apply { isAccessible = true }
        val initialize = type.getDeclaredMethod("initializeConnection", Function0::class.java)
            .apply { isAccessible = true }
        val failAfterRegistration: () -> Unit = {
            registered.setBoolean(service, true)
            throw SecurityException("Android rejected the service configuration")
        }
        assertNull(EngineerModeActivationService.current())
        try {
            val success: () -> Unit = {}
            assertEquals(true, initialize.invoke(service, success))
            assertEquals(false, initialize.invoke(service, failAfterRegistration))
            assertFalse(EngineerModeActivationService.isConnected())
            assertFalse(registered.getBoolean(service))

            assertEquals(true, initialize.invoke(service, success))
            assertEquals(service, EngineerModeActivationService.current())
            service.onUnbind(Intent())
            assertFalse(EngineerModeActivationService.isConnected())

            val replacement = EngineerModeActivationService()
            assertEquals(true, initialize.invoke(replacement, success))
            assertEquals(false, initialize.invoke(service, failAfterRegistration))
            assertEquals(replacement, EngineerModeActivationService.current())
            assertFalse(registered.getBoolean(service))
        } finally {
            instance.set(null, null)
        }
    }

    @Test
    fun launcherShowsOnlyReinstallStatus() {
        assertReinstallStatus(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClass(app, MainActivity::class.java),
            R.string.tab_maintenance,
            R.string.activation_title,
            R.string.dock_all_apps,
        )
    }

    @Test
    fun assistantShowsOnlyReinstallStatus() {
        assertReinstallStatus(
            Intent(app, DockActivity::class.java).setAction(Intent.ACTION_ASSIST),
            R.string.dock_all_apps,
            R.string.dock_console,
        )
    }

    @Test
    fun staleDockDocumentShowsReinstallStatusWithoutLaunchingDock() {
        val uri = DocumentsContract.buildDocumentUri(
            DockDocument.authority(app.packageName),
            DockDocument.DOCUMENT_ID,
        )
        val intent = Intent(Intent.ACTION_VIEW)
            .setClass(app, DockDocumentActivity::class.java)
            .setDataAndType(uri, DockDocument.MIME_TYPE)
        val application = app.applicationContext as TekitApplication
        val dockLaunch = instrumentation.addMonitor(DockActivity::class.java.name, null, true)
        try {
            assertEquals(RuntimeRole.UNSUPPORTED, application.role)
            assertReinstallStatus(intent, R.string.dock_all_apps, R.string.dock_console)
            assertEquals(0, dockLaunch.hits)
            assertEquals(RuntimeRole.UNSUPPORTED, application.role)
        } finally {
            instrumentation.removeMonitor(dockLaunch)
        }
    }

    @Test
    fun vpnEntryShowsOnlyReinstallStatus() {
        assertReinstallStatus(
            Intent(app, MainUserVpnActivity::class.java),
            R.string.vpn_main_title,
            R.string.vpn_policy_title,
            R.string.companion_connection_status,
            R.string.connect_companion_action,
            R.string.network_vpn_start,
            R.string.status_sharing_receive,
        )
    }

    @Test
    fun primaryConnectionShowsOnlyReinstallStatus() {
        assertReinstallStatus(
            PrimaryConnectionActivity.connectCompanionIntent(app),
            R.string.status_sharing_title,
            R.string.status_sharing_outgoing,
            R.string.status_sharing_pair_action,
            R.string.status_sharing_revoke,
        )
    }

    @Test
    fun companionConnectionShowsOnlyReinstallStatus() {
        assertReinstallStatus(
            CompanionConnectionActivity.intent(app),
            R.string.status_sharing_title,
            R.string.status_sharing_incoming,
            R.string.status_sharing_pair_instructions,
            R.string.status_sharing_revoke,
            R.string.accessibility_health_section,
        )
    }

    private fun assertReinstallStatus(intent: Intent, vararg hiddenLabels: Int) {
        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        try {
            assertShown(R.string.status_title)
            assertShown(R.string.management_companion_authority_title)
            assertShown(R.string.management_companion_authority_message)
            for (label in hiddenLabels) {
                val text = app.getString(label)
                assertFalse("Tekit showed $text", device.hasObject(By.pkg(app.packageName).text(text)))
            }
            assertFalse(
                "Reinstall guidance exposed a clickable control",
                device.hasObject(By.pkg(app.packageName).clickable(true)),
            )
            assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
        } finally {
            if (device.currentPackageName == app.packageName) device.pressBack()
        }
    }

    private fun assertShown(label: Int) {
        val text = app.getString(label)
        assertTrue(
            "Tekit did not show $text",
            device.wait(Until.hasObject(By.pkg(app.packageName).text(text)), 10_000) == true,
        )
    }
}
