package app.tekit.daemon.adb

import app.tekit.daemon.common.Framework
import app.tekit.protocol.ResolveUidParams
import app.tekit.protocol.ResolveUidResult

internal object AdbServices {
    fun resolveUid(params: ResolveUidParams): ResolveUidResult = Framework.call("package manager query failed") {
        ResolveUidResult(params.packageName, Framework.packageUid(params.packageName, params.userId))
    }
}
