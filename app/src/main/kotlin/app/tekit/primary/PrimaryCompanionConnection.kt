package app.tekit.primary

import android.content.Context
import android.content.Intent
import app.tekit.ManagementAuthority
import app.tekit.sharing.ProfileStatusSharingActivity
import app.tekit.sharing.PrimarySharingView

/** Starts Companion connection from Primary's settings. */
internal object PrimaryCompanionConnection {
    fun start(context: Context, sharing: PrimarySharingView): Intent? =
        if (canConnect(ManagementAuthority(context)::primaryAllowed, sharing)) {
            ProfileStatusSharingActivity.connectCompanionIntent(context)
        } else {
            null
        }

    internal fun canConnect(
        primaryAllowed: () -> Boolean,
        sharing: PrimarySharingView,
    ): Boolean = sharing == PrimarySharingView.Inactive && primaryAllowed()
}
