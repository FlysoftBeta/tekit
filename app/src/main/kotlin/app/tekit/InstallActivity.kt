package app.tekit

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.tekit.primary.apps.InstallTarget
import app.tekit.ui.InstallAction
import app.tekit.ui.InstallMode
import app.tekit.ui.InstallScreen
import app.tekit.ui.InstallViewModel
import app.tekit.ui.ManagementGatedActivity
import kotlinx.coroutines.launch

/** Opens a package for installation in the current profile. */
open class InstallActivity internal constructor(private val target: InstallTarget) : ManagementGatedActivity() {
    constructor() : this(InstallTarget.MANAGED_PROFILE)

    private val model: InstallViewModel by viewModels {
        viewModelFactory { initializer { InstallViewModel(application, target) } }
    }

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val tekit = application as TekitApplication
        enableEdgeToEdge()
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        model.prepare(uri)
        if (model.target == InstallTarget.MANAGED_PROFILE) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    model.confirmation.pending.collect { request ->
                        if (request == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@collect
                        model.confirmation.launch(request) { prompt ->
                            if (!checkManagementAccess()) {
                                throw SecurityException(getString(R.string.management_reinstall_primary))
                            }
                            startActivity(prompt)
                        }
                    }
                }
            }
        }
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val selected by model.selected.collectAsStateWithLifecycle()
            val mode = when (model.target) {
                InstallTarget.MANAGED_PROFILE -> InstallMode.PROFILE
                InstallTarget.MAIN_USER -> {
                    val snapshot by tekit.primaryRuntime.snapshotFlow.collectAsStateWithLifecycle()
                    if (snapshot.daemonReady) InstallMode.OUTSIDE_READY else InstallMode.OUTSIDE_OFFLINE
                }
            }
            InstallScreen(
                state = state,
                selected = selected,
                mode = mode,
                onToggleSplit = model::toggleSplit,
                onResetSplits = model::resetSplits,
                onAction = { action ->
                    when (action) {
                        InstallAction.Install -> model.install()
                        InstallAction.Register -> model.registerOutside()
                        InstallAction.ConfirmRegistration -> model.confirmOutsideRegistration()
                        InstallAction.Review, InstallAction.ChangeSplits -> model.review()
                        InstallAction.OpenTekit -> startActivity(
                            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                        is InstallAction.OpenApp -> {
                            startActivity(action.intent)
                            finish()
                        }
                        InstallAction.Close -> finish()
                    }
                },
            )
        }
    }
}

/** Opens packages selected by the outside apps page. */
class OutsideInstallActivity : InstallActivity(InstallTarget.MAIN_USER)
