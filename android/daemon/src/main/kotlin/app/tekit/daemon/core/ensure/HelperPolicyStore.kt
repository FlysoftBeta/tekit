package app.tekit.daemon.core.ensure

import android.content.ContentValues
import android.content.IContentProvider
import android.net.Uri
import app.tekit.daemon.core.provider.MdmProvider
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * Owns one row in the OEM mdmservice helper-policy table, identified by its [device] payload.
 *
 * Writing a row through [Endpoints.MDM_POLICY_HELPER_AUTHORITY] both persists it in mdmservice's own
 * database (so its UID owns the write) and notifies its policy observer, which re-merges the policy
 * sources and re-applies the device policy. The merged device policy is a map of `DevComponent.Code`
 * to state (`0` disabled, `1` allowed, `2` unset); this row sets its components to `1`, so the MDM
 * stops the matching restriction. tekit owns exactly the row whose `DEVICE` equals [device] and never
 * touches other rows.
 */
internal class HelperPolicyStore(
    private val device: String,
    private val type: Int,
) {
    private val provider = MdmProvider(
        name = "helper policy",
        authority = Endpoints.MDM_POLICY_HELPER_AUTHORITY,
        uri = Uri.parse(Endpoints.MDM_POLICY_HELPER_URI),
    )
    private val selectionArgs = arrayOf(device)

    /**
     * Updates tekit's row in place, inserting it only when missing. Keeping the `_id` notifies the
     * observer without a moment in which the policy stops allowing the components.
     */
    suspend fun assert() = provider.session { handle ->
        val values = ContentValues().apply {
            put(Endpoints.MDM_POLICY_DEVICE_KEY, device)
            put(Endpoints.MDM_POLICY_TYPE_KEY, type)
        }
        val updated = mutate(handle, "update", values, SELECTION)
        if (updated < 0) {
            throw RpcException(ErrorCode.INTERNAL, "the MDM could not update the helper policy")
        }
        if (updated == 0) {
            mutate(handle, "insert", values, null)
        }
    }

    /** Deletes tekit's row and leaves OEM rows alone. */
    suspend fun remove() = provider.session { handle ->
        val deleted = mutate(handle, "delete", null, SELECTION)
        if (deleted < 0) {
            throw RpcException(ErrorCode.INTERNAL, "the MDM could not remove the helper policy")
        }
    }

    /** Returns the row count of `update`/`delete`, and 0 for `insert`. */
    private fun mutate(
        handle: IContentProvider,
        method: String,
        values: ContentValues?,
        selection: String?,
    ): Int {
        val result = provider.invoke(
            handle,
            method,
            MdmProvider.Args(values = values, selection = selection, selectionArgs = selectionArgs),
        )
        return result as? Int ?: 0
    }

    private companion object {
        private const val SELECTION = "${Endpoints.MDM_POLICY_DEVICE_COLUMN}=?"
    }
}
