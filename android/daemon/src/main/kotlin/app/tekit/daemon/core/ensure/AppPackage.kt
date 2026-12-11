package app.tekit.daemon.core.ensure

import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Null only while the App is not installed; any other failure reaches the caller. */
internal fun appUidOrNull(): Int? = try {
    Framework.packageUid(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
} catch (failure: RpcException) {
    if (failure.code != ErrorCode.NOT_FOUND) throw failure
    null
}

/** Null only while the OEM mdmservice is not installed; any other failure reaches the caller. */
internal fun mdmserviceUidOrNull(): Int? = try {
    Framework.packageUid(Endpoints.MDM_SERVICE_PACKAGE, Endpoints.USER_ID)
} catch (failure: RpcException) {
    if (failure.code != ErrorCode.NOT_FOUND) throw failure
    null
}
