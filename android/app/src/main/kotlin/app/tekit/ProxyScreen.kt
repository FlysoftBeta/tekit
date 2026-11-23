package app.tekit

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.SectionCard
import app.tekit.ui.labelRes
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState

@Composable
internal fun ProxyScreen(onMihomo: () -> Unit) {
    val context = LocalContext.current
    val environment: EnvironmentViewModel = viewModel()
    val environmentState by environment.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) { environment.refresh() }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) environment.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { environment.refresh() }
    val authorize = {
        val intent = VpnController.consentIntent(context)
        if (intent == null) environment.refresh() else consentLauncher.launch(intent)
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            VpnCard(
                state = vpnState,
                setup = environmentState.vpnSetup,
                consentRequired = environmentState.vpnConsentRequired,
                onAuthorize = authorize,
                onStart = { VpnController.start(context) },
                onStop = { VpnController.stop(context) },
            )
        }
        item {
            AlwaysOnCard(
                state = environmentState,
                onOpenSettings = {
                    val intent = Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                },
            )
        }
        item { MihomoCard(onMihomo) }
    }
}

@Composable
private fun VpnCard(
    state: VpnState,
    setup: VpnSetup?,
    consentRequired: Boolean,
    onAuthorize: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val configured = setup?.ready == true
    SectionCard(stringResource(R.string.proxy_vpn_title)) {
        Text(
            text = when {
                setup == null -> stringResource(R.string.home_vpn_checking)
                !configured -> stringResource(R.string.proxy_vpn_unconfigured)
                else -> stringResource(state.labelRes())
            },
            color = when {
                !configured -> MaterialTheme.colorScheme.onSurfaceVariant
                state is VpnState.Running -> MaterialTheme.colorScheme.primary
                state is VpnState.Failed -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurface
            },
            style = MaterialTheme.typography.headlineSmall,
        )
        if (setup != null) {
            if (!setup.catalogs) {
                RequirementLine(stringResource(R.string.proxy_vpn_missing_catalogs))
            }
            if (!setup.certificates) {
                RequirementLine(stringResource(R.string.proxy_vpn_missing_certs))
            }
            if (setup.catalogs && setup.certificates && !setup.profile) {
                RequirementLine(
                    stringResource(
                        R.string.proxy_vpn_missing_profile,
                        setup.profileError ?: stringResource(R.string.vpn_failed),
                    ),
                )
            }
        }
        if (state is VpnState.Failed) {
            Text(state.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Text(
            text = stringResource(
                if (consentRequired) R.string.proxy_vpn_consent_required else R.string.proxy_vpn_consent_granted,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        if (setup != null && !configured) {
            Text(
                text = stringResource(R.string.proxy_vpn_requirement),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (consentRequired) {
                Button(onClick = onAuthorize) {
                    Text(stringResource(R.string.proxy_vpn_authorize))
                }
            }
            when (state) {
                is VpnState.Running -> Button(onClick = onStop) {
                    Text(stringResource(R.string.proxy_vpn_stop))
                }
                is VpnState.Starting -> Button(onClick = {}, enabled = false) {
                    Text(stringResource(R.string.vpn_starting))
                }
                else -> Button(onClick = onStart, enabled = configured && !consentRequired) {
                    Text(stringResource(R.string.proxy_vpn_start))
                }
            }
        }
    }
}

@Composable
private fun RequirementLine(text: String) {
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun AlwaysOnCard(state: EnvironmentUiState, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val appName = stringResource(R.string.app_name)
    val packageLabel = when (val current = state.alwaysOnPackage) {
        null -> stringResource(R.string.proxy_always_on_unset)
        context.packageName -> appName
        else -> current
    }
    SectionCard(stringResource(R.string.proxy_always_on_title)) {
        Text(stringResource(R.string.proxy_always_on_current, packageLabel))
        Text(
            stringResource(
                R.string.proxy_always_on_lockdown,
                stringResource(if (state.lockdown) R.string.status_on else R.string.status_off),
            ),
        )
        Text(
            text = stringResource(R.string.proxy_always_on_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = onOpenSettings) {
            Text(stringResource(R.string.proxy_open_vpn_settings))
        }
    }
}

@Composable
private fun MihomoCard(onMihomo: () -> Unit) {
    SectionCard(stringResource(R.string.proxy_mihomo_title)) {
        Text(
            text = stringResource(R.string.proxy_mihomo_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = onMihomo) {
            Text(stringResource(R.string.proxy_mihomo_edit))
        }
    }
}
