package app.tekit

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
