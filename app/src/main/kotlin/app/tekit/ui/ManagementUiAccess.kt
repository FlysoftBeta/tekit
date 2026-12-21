package app.tekit.ui

import app.tekit.RuntimeRole
import app.tekit.verifyManagementAuthority

internal enum class ManagementUiAccess {
    ALLOWED,
    REINSTALL,
    CLOSE,
}

internal fun managementUiAccess(
    requiredRole: RuntimeRole?,
    processRole: RuntimeRole,
    resolveLiveRole: () -> RuntimeRole,
): ManagementUiAccess {
    val authorized = verifyManagementAuthority {
        val liveRole = resolveLiveRole()
        liveRole != RuntimeRole.UNSUPPORTED && liveRole == processRole
    }
    return when {
        !authorized -> ManagementUiAccess.REINSTALL
        requiredRole != null && requiredRole != processRole -> ManagementUiAccess.CLOSE
        else -> ManagementUiAccess.ALLOWED
    }
}

/** Registers the observers for one activity start/stop interval on the main thread. */
internal fun observeManagementUiAccess(
    onChanged: () -> Unit,
    registerOwner: (() -> Unit) -> (() -> Unit),
    registerPointer: ((() -> Unit) -> (() -> Unit))?,
    onCleanupFailure: (RuntimeException) -> Unit,
): () -> Unit {
    fun unregister(observer: () -> Unit) {
        try {
            observer()
        } catch (failure: RuntimeException) {
            onCleanupFailure(failure)
        }
    }

    var callback: (() -> Unit)? = null
    val notifyChanged: () -> Unit = { callback?.invoke() }
    val unregisterOwner = registerOwner(notifyChanged)
    val unregisterPointer = try {
        registerPointer?.invoke(notifyChanged)
    } catch (failure: RuntimeException) {
        unregister(unregisterOwner)
        throw failure
    }
    callback = onChanged

    return {
        if (callback != null) {
            callback = null
            unregisterPointer?.let(::unregister)
            unregister(unregisterOwner)
        }
    }
}
