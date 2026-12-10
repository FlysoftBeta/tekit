package app.tekit.daemon.core.mdm

import app.tekit.daemon.core.deploy.Release
import app.tekit.daemon.core.deploy.SelfRecord
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmAppRow

/**
 * A package tekit owns a row for in the mdmservice catalogue. The owned set is the install scope plus
 * the one always-present member, [Self]. The two variants differ only in where the base row's
 * intrinsic metadata comes from; disguise and hiding are applied uniformly by [OwnedAppStore].
 */
internal sealed interface OwnedApp {
    val packageName: String

    /** The intrinsic row before [SelfRecord.ownedRow] overlays the owned-app identity and hiding. */
    fun baseRow(): MdmAppRow

    /** tekit itself: derived from the active release manifest, never in scope, never removed. */
    object Self : OwnedApp {
        override val packageName: String = Endpoints.APP_PACKAGE
        override fun baseRow(): MdmAppRow = SelfRecord.row(Release.manifestOrThrow())
    }

    /** A third-party app tekit installs: metadata from its local APK. */
    data class Managed(val app: MdmApp) : OwnedApp {
        override val packageName: String = app.packageName
        override fun baseRow(): MdmAppRow = MdmAppRow.fromMdmApp(app)
    }

    companion object {
        /**
         * The owned app for an install payload. A payload for tekit's own package is [Self] so its
         * row is always derived from the manifest, never from the caller-supplied metadata.
         */
        fun of(app: MdmApp): OwnedApp =
            if (app.packageName == Endpoints.APP_PACKAGE) Self else Managed(app)
    }
}
