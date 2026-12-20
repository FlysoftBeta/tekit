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
import app.tekit.companion.CompanionVpnStartup
import app.tekit.protocol.describe
import app.tekit.sharing.ProfileStatusSharingActivity
import app.tekit.ui.LinkItem
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.PageContent
import app.tekit.ui.ProductUiEntry
import app.tekit.ui.ProfileVpnSessionStatus
import app.tekit.ui.SettingsItem
import app.tekit.ui.SettingsSection
import app.tekit.ui.TekitIcons
import app.tekit.ui.TekitTheme
import app.tekit.ui.localVpnReadiness
import app.tekit.ui.vpnStateLabel
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.CrossProfileVpnState
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnStartupPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows Main User VPN state and the cross-profile session. */
class MainUserVpnActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.COMPANION_VPN

    override fun onProductCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                Scaffold { insets ->
                    Box(Modifier.padding(insets)) {
                        val state by VpnController.state.collectAsStateWithLifecycle()
                        val session by CrossProfileVpnSession.state.collectAsStateWithLifecycle()
                        val wanted by CrossProfileVpnSession.vpnWanted.collectAsStateWithLifecycle()
                        val readiness = localVpnReadiness(wanted)
                        val scope = rememberCoroutineScope()
                        PageContent {
                            SettingsSection(stringResource(R.string.vpn_main_title)) {
                                SettingsItem(
                                    title = stringResource(R.string.vpn_policy_title),
                                    summary = stringResource(readiness.label),
                                )
                                SettingsItem(
                                    title = stringResource(R.string.network_vpn_state),
                                    summary = vpnStateLabel(this@MainUserVpnActivity, state),
                                )
                                ProfileVpnSessionStatus(session)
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
                                if (session == CrossProfileVpnState.Disconnected) {
                                    SettingsItem(
                                        title = stringResource(R.string.connect_companion_action),
                                        summary = stringResource(R.string.vpn_pair_main_instructions),
                                    )
                                } else if (session == CrossProfileVpnState.Connected &&
                                    wanted == true && !VpnStartupPolicy.isLive(state) &&
                                    readiness in retryablePolicyStates
                                ) {
                                    LinkItem(
                                        title = stringResource(R.string.network_vpn_start),
                                        icon = TekitIcons.Vpn,
                                        onClick = {
                                            if (!checkManagementAccess()) return@LinkItem
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) {
                                                        CompanionVpnStartup.retryForwarder(this@MainUserVpnActivity)
                                                    }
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
                                        },
                                    )
                                }
                            }
                            SettingsSection(stringResource(R.string.status_sharing_title)) {
                                LinkItem(
                                    title = stringResource(R.string.status_sharing_receive),
                                    onClick = {
                                        if (checkManagementAccess()) {
                                            startActivity(ProfileStatusSharingActivity.intent(this@MainUserVpnActivity))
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
