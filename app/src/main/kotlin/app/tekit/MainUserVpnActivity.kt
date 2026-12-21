package app.tekit

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.protocol.describe
import app.tekit.sharing.CompanionConnectionActivity
import app.tekit.ui.CompanionConnectionStatus
import app.tekit.ui.LinkItem
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.PageContent
import app.tekit.ui.SettingsItem
import app.tekit.ui.SettingsSection
import app.tekit.ui.TekitIcons
import app.tekit.ui.TekitTheme
import app.tekit.ui.VpnRecovery
import app.tekit.ui.localVpnReadiness
import app.tekit.ui.vpnStateLabel
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnStartupPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Shows Main User VPN state and the Companion connection. */
class MainUserVpnActivity : ManagementGatedActivity() {
    override val requiredRole get() = RuntimeRole.COMPANION

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val companion = checkNotNull((application as TekitApplication).companionRuntime)
        val vpn = companion.vpnStartup
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                Scaffold { insets ->
                    Box(Modifier.padding(insets)) {
                        val preferences by companion.livePrimaryPreferences.collectAsStateWithLifecycle()
                        val wanted = preferences?.vpnWanted
                        val scope = rememberCoroutineScope()
                        val retryForwarder: () -> Unit = retry@{
                            if (!checkManagementAccess()) return@retry
                            scope.launch {
                                try {
                                    vpn.retryForwarder(this@MainUserVpnActivity)
                                } catch (failure: CancellationException) {
                                    throw failure
                                } catch (failure: Exception) {
                                    Toast.makeText(
                                        this@MainUserVpnActivity,
                                        failure.describe(),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        }
                        PageContent {
                            SettingsSection(stringResource(R.string.vpn_main_title)) {
                                CompanionConnectionStatus(connected = preferences != null)
                                SettingsItem(
                                    title = stringResource(R.string.vpn_intent_title),
                                    summary = stringResource(
                                        when (wanted) {
                                            true -> R.string.vpn_intent_on
                                            false -> R.string.vpn_intent_off
                                            null -> R.string.vpn_intent_unknown
                                        },
                                    ),
                                )
                                if (wanted != null) {
                                    val state by vpn.state.collectAsStateWithLifecycle()
                                    val readiness = localVpnReadiness(wanted)
                                    SettingsItem(
                                        title = stringResource(R.string.vpn_policy_title),
                                        summary = stringResource(readiness.label),
                                    )
                                    SettingsItem(
                                        title = stringResource(R.string.network_vpn_state),
                                        summary = vpnStateLabel(this@MainUserVpnActivity, state),
                                    )
                                    if (wanted && !VpnStartupPolicy.isLive(state) &&
                                        readiness in retryablePolicyStates
                                    ) {
                                        LinkItem(
                                            title = stringResource(R.string.network_vpn_start),
                                            icon = TekitIcons.Vpn,
                                            onClick = retryForwarder,
                                        )
                                    }
                                    VpnRecovery(
                                        wanted,
                                        readiness,
                                        canRecover = vpn::canRecover,
                                        onRetry = retryForwarder,
                                    )
                                }
                            }
                            SettingsSection(stringResource(R.string.status_sharing_title)) {
                                LinkItem(
                                    title = stringResource(R.string.status_sharing_receive),
                                    onClick = {
                                        if (checkManagementAccess()) {
                                            startActivity(CompanionConnectionActivity.intent(this@MainUserVpnActivity))
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val retryablePolicyStates = setOf(
            ProfileVpnReadiness.READY,
            ProfileVpnReadiness.NEEDS_CONFIGURATION,
            ProfileVpnReadiness.NEEDS_AUTHORIZATION,
        )
    }
}
