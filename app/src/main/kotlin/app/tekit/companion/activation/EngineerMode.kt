package app.tekit.companion.activation

import android.content.ComponentName
import android.content.Intent
import app.tekit.protocol.Endpoints

/** Opens the vendor's engineering-mode page in its own task. */
internal fun engineerModeIntent(): Intent =
    Intent()
        .setComponent(
            ComponentName(Endpoints.ENGINEER_MODE_PACKAGE, Endpoints.ENGINEER_MODE_ACTIVITY),
        )
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

/**
 * Whether the vendor page still owns the foreground. The activation overlay is removed only after
 * this turns false, so the user never sees the page flash when Home is still being applied.
 *
 * An unreadable active window (null) counts as left: at that point the service cannot drive the
 * page either, and a white overlay that waits forever would lock the device.
 */
internal fun engineeringModeInForeground(packageName: String?): Boolean =
    packageName == Endpoints.ENGINEER_MODE_PACKAGE
