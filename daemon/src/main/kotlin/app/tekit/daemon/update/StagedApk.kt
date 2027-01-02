package app.tekit.daemon.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.ParcelFileDescriptor
import app.tekit.daemon.mdm.SelfRow
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateToken
import java.security.MessageDigest

/** Reads the exact APK held by Android's uncommitted install session. */
internal class StagedApk private constructor(
    val row: MdmRow,
    private val signers: Set<Signature>,
) {
    fun checkInstalled(packages: Packages) {
        val installed = packages.getPackageInfo(Endpoints.APP_PACKAGE, SIGNING_FLAGS)
        checkReplacement(row.versionCode, installed.longVersionCode, signers == signersOf(installed))
    }

    companion object {
        @Suppress("DEPRECATION")
        private const val SIGNING_FLAGS = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES

        @Suppress("DEPRECATION")
        fun inspect(manager: PackageManager, staged: Installer.StagedInstall): StagedApk =
            staged.openBaseApk().use { input ->
                val size = input.channel.size()
                if (size !in 1..UpdateToken.MAX_APK_BYTES) reject("invalid staged APK size: $size")
                val info = ParcelFileDescriptor.dup(input.fd).use { fd ->
                    // PackageManager parses the archive in this process. This path reopens our FD.
                    val archive = "/proc/self/fd/${fd.fd}"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        manager.getPackageArchiveInfo(archive, PackageManager.PackageInfoFlags.of(SIGNING_FLAGS.toLong()))
                    } else {
                        manager.getPackageArchiveInfo(archive, SIGNING_FLAGS)
                    }
                } ?: reject("could not verify the staged update APK")
                checkPackage(info.packageName)
                val version = info.longVersionCode
                if (version !in 1..Int.MAX_VALUE.toLong()) reject("invalid self update version: $version")
                val signers = signersOf(info)
                val signer = signers.firstOrNull() ?: reject("the staged APK has no verified signer")
                val digest = MessageDigest.getInstance("MD5")
                input.channel.position(0)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
                StagedApk(
                    SelfRow.fromApk(
                        version.toInt(),
                        info.versionName?.takeIf { it.isNotBlank() } ?: version.toString(),
                        MessageDigest.getInstance("MD5").digest(signer.toByteArray()).toHex(),
                        digest.digest().toHex(),
                        size,
                    ),
                    signers,
                )
            }

        internal fun checkPackage(packageName: String) {
            if (packageName != Endpoints.APP_PACKAGE) {
                reject("self update must be ${Endpoints.APP_PACKAGE}, got $packageName")
            }
        }

        internal fun checkReplacement(version: Int, installed: Long, sameSigners: Boolean) {
            if (version < installed) reject("self update version $version is lower than the installed $installed")
            if (!sameSigners) reject("the self update signer does not match the installed App")
        }

        @Suppress("DEPRECATION")
        private fun signersOf(info: PackageInfo): Set<Signature> =
            (info.signingInfo?.apkContentsSigners ?: info.signatures).orEmpty().toSet()

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        private fun reject(message: String): Nothing = throw RpcException(ErrorCode.BAD_REQUEST, message)
    }
}
