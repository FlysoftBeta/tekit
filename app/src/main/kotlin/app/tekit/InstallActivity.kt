package app.tekit

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.tekit.ui.InstallScreen
import app.tekit.ui.InstallViewModel
import app.tekit.ui.ManagementGatedActivity
import kotlinx.coroutines.launch

/** Opens a package for installation in the current profile. */
open class InstallActivity : ManagementGatedActivity() {
    private val model: InstallViewModel by viewModels()
    internal open val outside: Boolean get() = false

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val tekit = application as TekitApplication
        enableEdgeToEdge()
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        model.prepare(uri, outside)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.confirmations.collect { confirmation ->
                    if (!checkManagementAccess()) {
                        confirmation.launched.completeExceptionally(
                            SecurityException(getString(R.string.management_reinstall_primary)),
                        )
                        return@collect
                    }
                    try {
                        startActivity(confirmation.intent)
                        confirmation.launched.complete(Unit)
                    } catch (failure: ActivityNotFoundException) {
                        confirmation.launched.completeExceptionally(failure)
                    } catch (failure: SecurityException) {
                        confirmation.launched.completeExceptionally(failure)
                    }
                }
            }
        }
        val runtime = tekit.primaryRuntime
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val selected by model.selected.collectAsStateWithLifecycle()
            val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
            InstallScreen(
                state = state,
                selected = selected,
                connected = !outside || snapshot.daemonReady,
                outside = outside,
                onToggleSplit = model::toggleSplit,
                onResetSplits = model::resetSplits,
                onReview = model::review,
                onInstall = model::install,
                onRegister = model::register,
                onConfirmRegistration = model::confirmRegistration,
                onInstallSettings = {
                    try {
                        val source = Uri.fromParts("package", packageName, null)
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, source))
                    } catch (_: ActivityNotFoundException) {
                        showInstallSettingsUnavailable()
                    } catch (_: SecurityException) {
                        showInstallSettingsUnavailable()
                    }
                },
                onOpenTekit = {
                    startActivity(
                        Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
                onLaunch = { launch ->
                    startActivity(launch)
                    finish()
                },
                onClose = ::finish,
            )
        }
    }

    private fun showInstallSettingsUnavailable() {
        Toast.makeText(this, R.string.install_settings_unavailable, Toast.LENGTH_SHORT).show()
    }
}

/** Opens packages selected by the outside apps page. */
class OutsideInstallActivity : InstallActivity() {
    override val outside: Boolean get() = true
}
