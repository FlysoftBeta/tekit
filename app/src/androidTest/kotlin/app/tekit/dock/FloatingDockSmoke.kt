package app.tekit.dock

import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.DockActivity
import app.tekit.R
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.DockOpenMode
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** Runs inside the disposable Android 9 work profile used by the blocked-install smoke. */
internal fun assertFloatingDock(app: TekitApplication, device: UiDevice, assertDockVisible: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val runtime = app.primaryRuntime
    val storage = app.createDeviceProtectedStorageContext()
    val record = File(storage.filesDir, AppStateStore.FILE_NAME)
    val profileUser = currentUserId()
    val packageName = app.packageName
    val floatingButton = By.pkg(packageName).desc(app.getString(R.string.dock_label)).clickable(true)

    fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    fun overlayAppOp(): String {
        val result = shell("appops get --user $profileUser $packageName SYSTEM_ALERT_WINDOW")
        val mode = OVERLAY_MODE.find(result)?.groupValues?.get(1)
        return mode ?: when {
            result.lineSequence().any { it.trim() == "No operations." } -> "default"
            else -> error("Could not read the profile's SYSTEM_ALERT_WINDOW AppOp: ${result.trim()}")
        }
    }

    fun setOverlayAppOp(mode: String) {
        shell("appops set --user $profileUser $packageName SYSTEM_ALERT_WINDOW $mode")
        assertEquals("The profile overlay AppOp must match the requested fixture mode", mode, overlayAppOp())
    }

    fun setDockMode(mode: DockOpenMode) {
        runBlocking { withTimeout(UI_TIMEOUT_MS) { runtime.setDockOpenMode(mode) } }
        val savedMode = AppStateCodec.decodeCurrentRecord(record.readBytes()).dockOpenMode
        assertEquals("Dock mode must be saved", mode, savedMode)
    }

    val initialMode = runtime.state.dockOpenMode
    val initialAppOp = overlayAppOp()
    try {
        setOverlayAppOp("ignore")
        setDockMode(DockOpenMode.OVERLAY)
        assertFalse("Overlay authorization must be denied before the test grant", Settings.canDrawOverlays(app))
        assertTrue(
            "The floating Dock button must be absent without authorization",
            device.wait(Until.gone(floatingButton), UI_TIMEOUT_MS) == true,
        )

        setOverlayAppOp("allow")
        assertTrue("The work profile must have overlay authorization", Settings.canDrawOverlays(app))
        val button = checkNotNull(device.wait(Until.findObject(floatingButton), UI_TIMEOUT_MS)) {
            "Android did not show the floating Dock button after the test grant"
        }
        button.click()
        assertDockVisible()

        var localDockResumed = false
        instrumentation.runOnMainSync {
            localDockResumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .any { it is DockActivity && it.application === app }
        }
        assertTrue("The floating button must open DockActivity in Primary", localDockResumed)
        assertTrue(
            "The floating button must hide while Dock is open",
            device.wait(Until.gone(floatingButton), UI_TIMEOUT_MS) == true,
        )

        assertTrue("Could not leave Dock using Back", device.pressBack())
        assertTrue(
            "The floating button must return after leaving Dock",
            device.wait(Until.hasObject(floatingButton), UI_TIMEOUT_MS) == true,
        )
        setOverlayAppOp("ignore")
        assertTrue(
            "Losing overlay access must hide the existing shortcut",
            device.wait(Until.gone(floatingButton), UI_TIMEOUT_MS) == true,
        )
        assertEquals(DockOpenMode.OVERLAY, runtime.state.dockOpenMode)
        setOverlayAppOp("allow")
        assertTrue(
            "Restoring overlay access must bring back the shortcut without reselecting Overlay",
            device.wait(Until.hasObject(floatingButton), UI_TIMEOUT_MS) == true,
        )
        setDockMode(DockOpenMode.OFF)
        assertTrue(
            "Selecting Off must remove the floating Dock button",
            device.wait(Until.gone(floatingButton), UI_TIMEOUT_MS) == true,
        )
    } finally {
        try {
            setDockMode(initialMode)
        } finally {
            setOverlayAppOp(initialAppOp)
        }
    }
}

private const val UI_TIMEOUT_MS = 8_000L
private val OVERLAY_MODE = Regex(
    "^SYSTEM_ALERT_WINDOW:\\s+(allow|ignore|deny|default|foreground)\\b",
    RegexOption.MULTILINE,
)
