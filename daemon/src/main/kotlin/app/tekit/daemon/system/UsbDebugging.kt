package app.tekit.daemon.system

import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Keeps the OEM USB helper policy and Android's ADB setting in step. */
internal class UsbDebugging(
    private val setHelperPolicy: (Boolean) -> Unit,
    private val setAdbEnabled: (Boolean) -> Boolean,
) {
    constructor(helperPolicy: HelperPolicyStore, settings: SettingsStore) : this(
        setHelperPolicy = { enabled ->
            if (enabled) helperPolicy.ensureUsbAdb() else helperPolicy.remove(HelperPolicyStore.USB_ADB_DEVICE)
        },
        setAdbEnabled = settings::setAdbEnabled,
    )

    fun reconcile(enabled: Boolean) {
        setHelperPolicy(enabled)
        if (!setAdbEnabled(enabled)) {
            val expected = if (enabled) "1" else "0"
            throw RpcException(ErrorCode.UNAVAILABLE, "adb_enabled did not read back as $expected")
        }
    }

    /** Gives the OEM control of the USB policy when Tekit is suspended or removed. */
    fun release() = setHelperPolicy(false)
}
