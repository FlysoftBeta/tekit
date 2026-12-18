package app.tekit.daemon.install

import android.os.ParcelFileDescriptor
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.requireInstallRequest

/**
 * The framework install primitive: validate the request, ensure the main-user install whitelist
 * and run one [Installer] PackageInstaller session (base + splits), with no MDM catalogue row
 * precondition and no `app.tekit` package restriction.
 *
 * The whitelist entry precedes the session because mdmservice removes a package that is not
 * whitelisted. The catalogue row is not read here and the MDM catalogue refresh is not sent here:
 * `mdm.install` keeps its upper row/version precondition and the MDM compositions that change
 * MDM-visible state send the refresh explicitly.
 */
internal class FrameworkInstall(private val addToWhitelist: (String) -> Unit) {
    /**
     * Validates the request and ensures the install whitelist without opening an install session.
     * An existing installation whose shared code is already current uses this when only the
     * whitelist is to be ensured.
     */
    fun ensureWhitelist(
        metadata: InstallMetadata,
        expected: List<ExpectedFile>,
        fileCount: Int,
        timeoutMs: Long,
    ) {
        requireInstallRequest(metadata, expected, fileCount, timeoutMs)
        addToWhitelist(metadata.packageName)
    }

    /**
     * Validates the request, ensures the whitelist and then runs [session]. [fileCount] is the
     * number of APK descriptors the session will read; [expected] describes them in the same
     * order.
     */
    fun <T> install(
        metadata: InstallMetadata,
        expected: List<ExpectedFile>,
        fileCount: Int,
        timeoutMs: Long,
        session: () -> T,
    ): T {
        ensureWhitelist(metadata, expected, fileCount, timeoutMs)
        return session()
    }
}

/** Builds the framework install primitive over the main-user settings. */
internal fun frameworkInstall(settings: SettingsStore): FrameworkInstall = FrameworkInstall(
    addToWhitelist = { packageName -> settings.addInstallWhitelist(packageName) },
)

/** Installs [fds] through this primitive and [installer]'s PackageInstaller session. */
internal fun FrameworkInstall.installFromFds(
    installer: Installer,
    fds: List<ParcelFileDescriptor>,
    expected: List<ExpectedFile>,
    metadata: InstallMetadata,
    timeoutMs: Long,
) {
    install(metadata, expected, fds.size, timeoutMs) {
        installer.installFromFds(fds, expected, metadata, timeoutMs)
    }
}
