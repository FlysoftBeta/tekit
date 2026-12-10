package app.tekit.daemon.core.mdm

import app.tekit.daemon.core.rootd.RootdProtocol
import app.tekit.protocol.Endpoints

/** The two OEM MDM databases tekit writes; each has its own setuid helper process. */
internal enum class MdmDatabase(val role: Int, val packageName: String) {
    STORE(RootdProtocol.HELPER_STORE, Endpoints.MDM_STORE_PACKAGE),
    SERVICE(RootdProtocol.HELPER_SERVICE, Endpoints.MDM_SERVICE_PACKAGE),
}
