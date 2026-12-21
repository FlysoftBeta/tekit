package app.tekit.daemon

import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints

/** The Primary session and package services scoped to its Managed Profile and Main User. */
internal class PrimaryBinding(val session: AppSession) {
    /** Identifies this attachment without retaining the session or its service wrappers. */
    val token = Any()

    // Both user scopes use the binders from Primary's bridge reply.
    val packages = Packages(session.packageManager, session.userId)
    val installer = Installer(packages, session.packageInstaller, session.userId)
    val mainPackages = Packages(session.packageManager, Endpoints.USER_ID)
    val mainInstaller = Installer(mainPackages, session.packageInstaller, Endpoints.USER_ID)
}
