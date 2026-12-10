package app.tekit.daemon.core.deploy

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException

/** Reads release files below the deployment directory; every daemon role may read them directly. */
internal object Release {
    /**
     * The release directory this process runs from: `teksystemd` and tekadbd are started with
     * `<release>/tekit.apk` as their classpath. A deployment boots the release it pushed from
     * `incoming/` before exchanging it into `current/`, so it starts its own release's tekrootd and
     * names its own boot command from here.
     */
    val home: String by lazy {
        val classpath = System.getProperty("java.class.path").orEmpty()
        val apk = File(classpath)
        check(apk.name == "tekit.apk" && apk.parent in setOf(Endpoints.CURRENT_DIR, Endpoints.INCOMING_DIR)) {
            "not started from a release: java.class.path is $classpath"
        }
        apk.parent
    }

    fun manifest(): ReleaseManifest? = manifestAt(Endpoints.CURRENT_DIR)

    /** The `version.json` of a release directory (`current/`, `incoming/`, `staging/current`, `previous/`). */
    fun manifestAt(directory: String): ReleaseManifest? {
        val file = File(directory, "version.json")
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.describe()}", failure)
        }
        return ManifestCodec.decode(text)
    }

    fun manifestOrThrow(): ReleaseManifest =
        manifest() ?: throw RpcException(ErrorCode.NOT_FOUND, "${Endpoints.VERSION_PATH} is missing")

    /**
     * Starts `current/teksystemd <argument>`. The launcher script is the release's own entry point,
     * so a release decides how it is started, never the release that hands over to it.
     */
    fun launch(argument: String) {
        try {
            ProcessBuilder("/system/bin/sh", Endpoints.SYSTEMD_SCRIPT, argument)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                .start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not start ${Endpoints.SYSTEMD_SCRIPT}: ${failure.describe()}", failure)
        }
    }

    fun currentApkSize(): Long = File(Endpoints.CURRENT_APK).length()
}
