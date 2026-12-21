package app.tekit.primary.apps

import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.tekit.OutsideInstallActivity
import app.tekit.R
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.bridge.IDaemonCallback
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.InstallFile
import app.tekit.protocol.InstalledPackageVersion
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageVersions
import app.tekit.protocol.RpcError
import app.tekit.protocol.decodeParams
import app.tekit.sharing.SmokeDaemon
import app.tekit.sharing.SmokeDaemon.Companion.reply
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** Runs only in the disposable work profile with the verified no-code APK. */
internal fun assertOutsideAppsActions(
    app: TekitApplication,
    device: UiDevice,
    uri: Uri,
    fixture: LocalApk,
    expectAutomaticCompanionSetup: Boolean,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val storage = app.createDeviceProtectedStorageContext()
    val record = File(storage.filesDir, AppStateStore.FILE_NAME)
    val packageName = fixture.packageName

    fun selector(text: String) = By.pkg(app.packageName).text(text)
    fun shown(text: String): UiObject2 = checkNotNull(device.wait(Until.findObject(selector(text)), WAIT_MS)) {
        val visible = device.findObjects(By.pkg(app.packageName)).mapNotNull { it.text }.take(25)
        "Outside Apps did not show '$text'; foreground=${device.currentPackageName}, visible=$visible"
    }
    fun shown(id: Int): UiObject2 = shown(app.getString(id))
    fun assertRecord(registered: Boolean, managed: Boolean) {
        val saved = AppStateCodec.decodeCurrentRecord(record.readBytes())
        assertEquals("Fixture in the saved registration scope", registered, packageName in saved.mdmScope)
        assertEquals("Fixture in the saved managed apps", managed, packageName in saved.managedApps)
        assertTrue("Fixture has an unsettled install claim", saved.installClaims.none { it.packageName == packageName })
    }

    assertRecord(registered = false, managed = false)
    assertFalse("Outside Apps smoke requires a disconnected Daemon registry", DaemonRegistry.isConnected())
    OutsideActionsDaemon(fixture, File(checkNotNull(uri.path)).readBytes()).use { daemon ->
        DaemonRegistry.attach(daemon)
        runBlocking {
            withTimeout(WAIT_MS) { app.primaryRuntime.snapshotFlow.first { it.daemonReady } }
        }

        val previewReads = daemon.versionReads.get()
        val install = instrumentation.startActivitySync(
            Intent(Intent.ACTION_VIEW, uri, app, OutsideInstallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            shown(fixture.label)
            val register = shown(R.string.apps_register)
            assertTrue("The preview must look up the fixture version", daemon.versionReads.get() > previewReads)
            assertFalse(
                "The preview reported an unknown version for a package confirmed absent",
                device.hasObject(selector(app.getString(R.string.install_outside_version_unobserved))),
            )
            assertEquals("Opening the APK sent a mutation", emptyList<String>(), daemon.mutations)

            val registrationReads = daemon.versionReads.get()
            register.click()
            shown(R.string.apps_register_done)
            assertTrue("Registration must read the current fixture version", daemon.versionReads.get() > registrationReads)
            assertEquals("Registration must send only the row write", listOf(Methods.MdmRowWrite.name), daemon.mutations)
            assertRecord(registered = true, managed = false)

            shown(R.string.apps_review_package).click()
            shown(R.string.install_action_install).click()
            shown(R.string.install_done)
            assertEquals(
                "The explicit install must send the APK without another row write",
                listOf(Methods.MdmRowWrite.name, Methods.MdmInstall.name),
                daemon.mutations,
            )
            assertRecord(registered = true, managed = true)
        } finally {
            instrumentation.runOnMainSync { install.finish() }
        }

        // The catalogue can lose a row while the package remains installed in Main User.
        daemon.registration = null
        val readbackReads = daemon.versionReads.get()
        val settings = instrumentation.startActivitySync(
            Intent(app, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            shown(R.string.tab_apps).click()
            shown(R.string.apps_tab_outside).click()
            val version = app.getString(R.string.apps_system_version_value, fixture.versionName, fixture.longVersionCode)
            val registration = app.getString(R.string.apps_outside_not_registered)
            shown(app.getString(R.string.apps_outside_status, version, registration))
            assertTrue("Outside Apps must read the fixture version independently", daemon.versionReads.get() > readbackReads)
        } finally {
            instrumentation.runOnMainSync { settings.finish() }
        }

        if (expectAutomaticCompanionSetup) {
            assertTrue(
                "The default Companion choice must request automatic setup on the ready Daemon",
                runBlocking { withTimeoutOrNull(WAIT_MS) { daemon.firstCompanionSetup.await() } } != null,
            )
        }
        assertEquals(
            "Automatic Companion setup requests during the connected smoke",
            if (expectAutomaticCompanionSetup) 1 else 0,
            daemon.companionSetupCalls.get(),
        )
    }
}

private const val WAIT_MS = 8_000L

private class OutsideActionsDaemon(private val fixture: LocalApk, private val apk: ByteArray) : SmokeDaemon() {
    @Volatile var registration: MdmRow? = null
    @Volatile private var installed: InstalledPackageVersion? = null
    val versionReads = AtomicInteger()
    val companionSetupCalls = AtomicInteger()
    val firstCompanionSetup = CompletableDeferred<Unit>()
    private val mutationCalls = CopyOnWriteArrayList<String>()
    val mutations: List<String> get() = mutationCalls.toList()

    override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
        when (method) {
            Methods.CompanionSetup.name -> {
                companionSetupCalls.incrementAndGet()
                val skipped = CompanionSetupFailure(RpcError(ErrorCode.UNAVAILABLE, "Companion setup is outside this fixture"))
                reply(callback, Methods.CompanionSetup, CompanionSetupResult(listOf(skipped)))
                firstCompanionSetup.complete(Unit)
            }
            Methods.PackageVersions.name -> {
                val params = Methods.PackageVersions.decodeParams(Json.parseToJsonElement(paramsJson))
                if (fixture.packageName in params.packageNames) versionReads.incrementAndGet()
                val versions = params.packageNames.associateWith { name -> installed.takeIf { name == fixture.packageName } }
                reply(callback, Methods.PackageVersions, PackageVersions(versions))
            }
            Methods.MdmApps.name -> {
                val entry = registration?.let { MdmApp(it, installed?.versionCode, installed?.versionName) }
                reply(callback, Methods.MdmApps, MdmApps(listOfNotNull(entry)))
            }
            Methods.MdmRowWrite.name -> {
                mutationCalls.add(method)
                val row = Methods.MdmRowWrite.decodeParams(Json.parseToJsonElement(paramsJson))
                check(row.packageName == fixture.packageName && row.versionCode.toLong() == fixture.longVersionCode)
                check(row.versionName == fixture.versionName && row.size == fixture.size && row.md5 == fixture.md5)
                registration = row
                reply(callback, Methods.MdmRowWrite, Unit)
            }
            Methods.MdmInstall.name, Methods.MdmUninstall.name, Methods.MdmRowDelete.name -> {
                mutationCalls.add(method)
                super.call(method, paramsJson, callback)
            }
            else -> super.call(method, paramsJson, callback)
        }
    }

    override fun callWithFiles(
        method: String,
        paramsJson: String,
        files: Array<out ParcelFileDescriptor>,
        callback: IDaemonCallback,
    ) {
        mutationCalls.add(method)
        check(method == Methods.MdmInstall.name)
        val params = Methods.MdmInstall.decodeParams(Json.parseToJsonElement(paramsJson))
        check(params.packageName == fixture.packageName && params.versionCode.toLong() == fixture.longVersionCode)
        check(params.files == listOf(InstallFile(fixture.size, fixture.md5)))
        val descriptor = files.single()
        // The local Binder caller still owns its descriptor. Read through a duplicate.
        ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(descriptor.fileDescriptor)).use { input ->
            check(input.readBytes().contentEquals(apk)) { "Install descriptor did not contain the fixture APK" }
            descriptor.checkError()
        }
        val version = InstalledPackageVersion(fixture.longVersionCode, fixture.versionName)
        installed = version
        reply(callback, Methods.MdmInstall, MdmInstalled(fixture.packageName, version.versionCode, version.versionName))
    }
}
