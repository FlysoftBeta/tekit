package app.tekit.daemon

import app.tekit.daemon.ensure.EnsureEngine
import app.tekit.daemon.ensure.PolicyScope
import app.tekit.daemon.ensure.mainPackageInstalled
import app.tekit.daemon.ensure.mainScopeAppUid
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.DisplayDensity
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints
import kotlinx.coroutines.CoroutineScope

/**
 * The main (user 0) resources one daemon instance uses.
 *
 * The main user is a fixed secondary scope of every daemon, so one owner holds the settings, package
 * services, display density, ensure engine and measured display baseline that the main-scope
 * operations use. The managed target App session supplies the package and installer binders when it
 * attaches; the main Companion session supplies the App UID while it is attached, otherwise the main
 * package service is queried.
 *
 * The ensure engine includes the Assistant and is gated by the main Companion installation state:
 * its loop and passes run only while `app.tekit` is installed for the main user.
 */
internal class MainScope(
    val settings: SettingsStore,
    val display: DisplayDensity,
    private val appOps: AppOps,
    private val helperPolicy: HelperPolicyStore,
    private val companionAppUid: () -> Int?,
) {
    @Volatile
    var packages: Packages? = null
        private set

    @Volatile
    var installer: Installer? = null
        private set

    @Volatile
    var ensureEngine: EnsureEngine? = null
        private set

    /** The main display density measured once, on Companion attach when absent or on the first measurement request. */
    @Volatile
    var baseline: Int? = null
        private set

    /** The main App UID: the attached Companion's UID, otherwise the main package lookup. */
    val appUid: Int?
        get() = mainScopeAppUid(companionAppUid()) {
            packages?.getPackageUid(Endpoints.APP_PACKAGE)
        }

    /** Whether the main-user `app.tekit` package is installed. */
    val mainCompanionInstalled: Boolean
        get() = mainPackageInstalled {
            packages?.getPackageUid(Endpoints.APP_PACKAGE)
        }

    /** Publishes the main package services carried by the managed target App session. */
    fun attach(session: AppSession) {
        val packages = Packages(session.packageManager, Endpoints.USER_ID)
        this.packages = packages
        installer = Installer(packages, session.packageInstaller, Endpoints.USER_ID)
        if (ensureEngine == null) {
            ensureEngine = EnsureEngine.forMainScope(
                policyScope = policyScope(),
                installed = { mainCompanionInstalled },
            )
        }
    }

    /** Withdraws the main package services when the target App session ends. */
    fun detach() {
        packages = null
        installer = null
    }

    /** Starts the main-user ensure loop when the main Companion is installed. */
    fun startEnsure(scope: CoroutineScope) {
        ensureEngine?.start(scope)
    }

    /** Starts or revives the main-user ensure loop when the main Companion is installed. */
    fun restartEnsure(scope: CoroutineScope) {
        ensureEngine?.restart(scope)
    }

    fun recordBaseline(density: Int) {
        baseline = density
    }

    private fun policyScope(): PolicyScope = PolicyScope(
        settings = settings,
        packages = { packages },
        appUid = { appUid },
        appOps = appOps,
        helperPolicy = helperPolicy,
    )
}
