package app.tekit.daemon

import app.tekit.daemon.ensure.EnsureEngine
import app.tekit.daemon.ensure.PolicyScope
import app.tekit.daemon.ensure.mainCompanionPresent
import app.tekit.daemon.ensure.mainPackageInstalled
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.system.DisplayDensity
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints
import kotlinx.coroutines.CoroutineScope

/**
 * The main (user 0) resources one daemon instance uses.
 *
 * This scope owns the settings, display density, ensure engine and measured display baseline.
 * Package services come from the current Primary binding. The permission snapshot uses an attached
 * Companion session or a main package lookup to determine whether Companion is present.
 *
 * The ensure engine includes the Assistant and is gated by the main Companion installation state:
 * its loop and passes run only while `app.tekit` is installed for the main user.
 */
internal class MainScope(
    val settings: SettingsStore,
    val display: DisplayDensity,
    private val helperPolicy: HelperPolicyStore,
    private val companionAttached: () -> Boolean,
    private val primaryBinding: () -> PrimaryBinding?,
) {
    val packages: Packages?
        get() = primaryBinding()?.mainPackages

    @Volatile
    var ensureEngine: EnsureEngine? = null
        private set

    /** The main display density measured once, on Companion attach when absent or on the first measurement request. */
    @Volatile
    var baseline: Int? = null
        private set

    /** Whether the main-user `app.tekit` package is installed. */
    val mainCompanionInstalled: Boolean
        get() = mainPackageInstalled {
            packages?.getPackageUid(Endpoints.APP_PACKAGE)
        }

    /** Creates the instance's Ensure engine before the first Primary binding is published. */
    fun initializeEnsure() {
        if (ensureEngine == null) {
            ensureEngine = EnsureEngine.forMainScope(
                policyScope = policyScope(),
                installed = { mainCompanionInstalled },
            )
        }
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
        companionPresent = {
            mainCompanionPresent(companionAttached()) {
                packages?.getPackageUid(Endpoints.APP_PACKAGE)
            }
        },
        helperPolicy = helperPolicy,
    )
}
