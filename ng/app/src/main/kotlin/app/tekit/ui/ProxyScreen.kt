package app.tekit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.R
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.delay

/** The metacubexd panel for the running kernel, with the kernel reload state overlaid. */
@Composable
internal fun ProxyScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val reload by VpnController.kernelReload.collectAsStateWithLifecycle()
    LaunchedEffect(reload) {
        if (reload is KernelReloadState.Succeeded) {
            delay(3_000)
            VpnController.dismissKernelReload()
        }
    }
    BackHandler(onBack = onBack)
    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("‹ ${stringResource(R.string.go_back)}") }
            Text(
                text = stringResource(R.string.proxy_panel),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (val state = vpnState) {
                is VpnState.Running -> DashboardView(
                    controller = state.controller,
                    secret = state.secret,
                    modifier = Modifier.fillMaxSize(),
                )
                VpnState.Starting -> ProxyStatus(
                    text = stringResource(R.string.proxy_vpn_starting),
                    progress = true,
                )
                VpnState.Stopped -> ProxyStatus(text = stringResource(R.string.proxy_vpn_stopped))
                is VpnState.Failed -> ProxyStatus(
                    text = stringResource(R.string.proxy_vpn_failed, state.message),
                    error = true,
                )
            }
            if (reload !is KernelReloadState.Idle) {
                ReloadBanner(
                    state = reload,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(8.dp),
                )
            }
        }
    }
}

@Composable
private fun ProxyStatus(text: String, progress: Boolean = false, error: Boolean = false) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (progress) {
            CircularProgressIndicator(Modifier.size(32.dp))
            Text(
                text = text,
                modifier = Modifier.padding(top = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text(
                text = text,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun ReloadBanner(state: KernelReloadState, modifier: Modifier = Modifier) {
    val error = state is KernelReloadState.Failed
    val container = if (error) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val content = if (error) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = container,
        contentColor = content,
        shadowElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (state) {
                KernelReloadState.Running -> {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.proxy_reloading), style = MaterialTheme.typography.bodySmall)
                }
                KernelReloadState.Succeeded -> Text(
                    stringResource(R.string.proxy_reload_succeeded),
                    style = MaterialTheme.typography.bodySmall,
                )
                is KernelReloadState.Failed -> Text(
                    text = stringResource(R.string.proxy_reload_failed, state.message),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
                KernelReloadState.Idle -> Unit
            }
            if (state !is KernelReloadState.Running) {
                TextButton(onClick = VpnController::dismissKernelReload) {
                    Text(stringResource(R.string.proxy_dismiss))
                }
            }
        }
    }
}
