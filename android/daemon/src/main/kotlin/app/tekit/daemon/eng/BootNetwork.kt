package app.tekit.daemon.eng

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.mitm.ApkFiles
import app.tekit.mitm.BuiltinMitm
import app.tekit.mitm.CertEntry
import app.tekit.mitm.CertSource
import app.tekit.mitm.MitmMode
import app.tekit.mitm.MitmServer
import app.tekit.protocol.BootNetworkConfig
import app.tekit.protocol.BootNetworkSpec
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.Closeable
import java.io.File

/**
 * Temporary MITM for bootstrap: redirects the target MDM applications' HTTP(S) traffic to a
 * transparent MITM server and serves the tekit APK from a fixed URL. [close] removes exactly the
 * redirect rules this instance added.
 */
internal class BootNetwork private constructor(
    private val server: MitmServer,
    private val redirect: IptablesRedirect,
) : Closeable {
    override fun close() {
        val failures = mutableListOf<String>()
        // Stop new connections before tearing the server down.
        try {
            redirect.close()
        } catch (failure: RpcException) {
            failures += failure.message ?: "could not remove redirect rules"
        }
        server.close()
        if (failures.isNotEmpty()) {
            throw RpcException(ErrorCode.IO_ERROR, failures.joinToString("; "))
        }
    }

    companion object {
        private const val USER_ID = 0

        fun start(config: BootNetworkConfig, md5: String): BootNetwork {
            val spec = config.spec
            requireSpec(spec)
            val apk = File(config.apkPath)
            if (!apk.isFile) {
                throw RpcException(ErrorCode.IO_ERROR, "boot network APK ${config.apkPath} does not exist")
            }
            val files = ApkFiles { requested -> apk.takeIf { requested == md5 } }
            val routes = BuiltinMitm.withApk(spec.serverHost, spec.apkPathPrefix, files)
            val certs = spec.certs.map { CertEntry(it.hostPattern, CertSource.Pem(it.pem)) }
            val server = MitmServer(routes = routes, certs = certs, mode = MitmMode.TRANSPARENT)
            val port = server.start()
            try {
                val uids = spec.targets.map { target ->
                    Framework.call("package manager query failed") {
                        Framework.packageUid(target, USER_ID)
                    }
                }
                val redirect = IptablesRedirect(port, uids, server.hasIpv6())
                redirect.add()
                return BootNetwork(server, redirect)
            } catch (failure: RpcException) {
                Log.e(engLogTag, "Could not set up boot network redirection", failure)
                server.close()
                throw failure
            }
        }

        fun requireSpec(spec: BootNetworkSpec) {
            if (spec.targets.isEmpty()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "boot network has no target packages")
            }
            if (spec.certs.isEmpty()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "boot network has no certificates")
            }
            if (spec.serverHost.isBlank() || !spec.apkPathPrefix.startsWith('/') ||
                !spec.apkPathPrefix.endsWith('/')
            ) {
                throw RpcException(ErrorCode.BAD_REQUEST, "invalid boot network host or path prefix")
            }
        }
    }
}
