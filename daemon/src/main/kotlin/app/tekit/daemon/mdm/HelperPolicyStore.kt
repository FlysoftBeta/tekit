package app.tekit.daemon.mdm

import android.content.ContentValues
import android.net.Uri
import app.tekit.daemon.system.ProviderClient
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * tekit's rows in the OEM mdmservice helper-policy table (`HELPER_POLICY`), written through its
 * `PolicyHelperProvider` so the writes land in mdmservice's database under its own UID and notify
 * the policy observer that re-applies the device policy.
 *
 * A row is identified by its `DEVICE` payload. The insert reads the lowercase `device`/`type` keys,
 * the selection uses the uppercase `DEVICE` column. tekit owns exactly the two rows below and never
 * touches another row. A row is updated in place, so the `_id` is kept and the observer sees a
 * continuing allowance rather than a remove-then-add.
 */
internal class HelperPolicyStore(private val providers: ProviderClient) {
    /** Allows USB (component 3) and ADB (component 19). */
    fun ensureUsbAdb() = ensure(USB_ADB_DEVICE)

    /** Allows Bluetooth (component 2). */
    fun ensureBluetooth() = ensure(BLUETOOTH_DEVICE)

    /** Deletes tekit's row for [device], leaving OEM rows alone. */
    fun remove(device: String) {
        if (device.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the helper-policy device payload is blank")
        }
        providers.withProvider(AUTHORITY) { provider ->
            providers.invoke(
                provider,
                URI,
                "delete",
                ProviderClient.Args(
                    selection = DEVICE_SELECTION,
                    selectionArgs = arrayOf(device),
                ),
            )
        }
    }

    private fun ensure(device: String) {
        providers.withProvider(AUTHORITY) { provider ->
            val values = ContentValues().apply {
                put(KEY_DEVICE, device)
                put(KEY_TYPE, TYPE)
            }
            val updated = providers.invoke(
                provider,
                URI,
                "update",
                ProviderClient.Args(
                    values = values,
                    selection = DEVICE_SELECTION,
                    selectionArgs = arrayOf(device),
                ),
            ) as? Int ?: 0
            if (updated == 0) {
                providers.invoke(provider, URI, "insert", ProviderClient.Args(values = values))
            }
        }
    }

    companion object {
        /** Device-policy payload allowing USB (3) and ADB (19). */
        const val USB_ADB_DEVICE = "{3:1,19:1}"

        /** Device-policy payload allowing Bluetooth (2). */
        const val BLUETOOTH_DEVICE = "{2:1}"

        /** The only helper-policy type the MDM reads (`HELPER_POLICY_USB_ENABLE`). */
        private const val TYPE = 1

        private const val AUTHORITY = Endpoints.MDM_SERVICE_HELPER_AUTHORITY
        private val URI: Uri = Uri.parse("content://$AUTHORITY/policy")
        private const val DEVICE_SELECTION = "DEVICE=?"
        private const val KEY_DEVICE = "device"
        private const val KEY_TYPE = "type"
    }
}
