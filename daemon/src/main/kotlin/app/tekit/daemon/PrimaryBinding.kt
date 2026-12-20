package app.tekit.daemon

import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints

/** The Primary session and both users' package services from its bridge reply. */
internal class PrimaryBinding(val session: AppSession) {
    /** Identifies this attachment without retaining the session or its service wrappers. */
    val token = Any()
    val packages = Packages(session.packageManager, session.userId)
    val installer = Installer(packages, session.packageInstaller, session.userId)
    val mainPackages = Packages(session.packageManager, Endpoints.USER_ID)
    val mainInstaller = Installer(mainPackages, session.packageInstaller, Endpoints.USER_ID)
}
