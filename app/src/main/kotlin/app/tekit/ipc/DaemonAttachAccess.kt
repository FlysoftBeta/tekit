package app.tekit.ipc

import app.tekit.RuntimeRole
import app.tekit.protocol.Endpoints

internal object DaemonAttachAccess {
    fun requireSystemCaller(callerUid: Int) {
        if (callerUid != Endpoints.SYSTEM_UID) {
            throw SecurityException("the bridge requires UID ${Endpoints.SYSTEM_UID}")
        }
    }

    fun requireMatchingCaller(pid: Int, uid: Int, callerPid: Int, callerUid: Int) {
        if (pid <= 0 || pid != callerPid) {
            throw SecurityException("the daemon pid $pid does not match a valid caller pid ($callerPid)")
        }
        if (uid != callerUid) {
            throw SecurityException("the daemon uid $uid does not match the caller $callerUid")
        }
    }

    fun targetAllowed(
        role: RuntimeRole,
        primaryAllowed: () -> Boolean,
        companionAllowed: () -> Boolean,
    ): Boolean = when (role) {
        RuntimeRole.PRIMARY -> primaryAllowed()
        RuntimeRole.COMPANION -> companionAllowed()
        RuntimeRole.UNSUPPORTED -> false
    }
}
