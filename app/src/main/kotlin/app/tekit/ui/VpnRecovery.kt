package app.tekit.ui

import android.app.Activity
import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.tekit.R
import app.tekit.permissions.AndroidPermissionSettings
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnStartupPolicy
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun localVpnReadiness(
    wanted: Boolean?,
    readReadiness: ((Boolean?) -> ProfileVpnReadiness)? = null,
): ProfileVpnReadiness {
    val context = LocalContext.current
    val read = remember(context, readReadiness) { readReadiness ?: ProfileVpnPolicy(context)::readiness }
    val readiness by produceState(ProfileVpnReadiness.UNAVAILABLE, read, wanted) {
        while (true) {
            value = withContext(Dispatchers.IO) { read(wanted) }
            delay(2_000)
        }
    }
    return readiness
}

internal fun canRetryPrimaryVpn(
    wanted: Boolean,
    readiness: ProfileVpnReadiness,
    state: VpnState,
): Boolean = wanted && readiness == ProfileVpnReadiness.READY && !VpnStartupPolicy.isLive(state)

/** Offers consent when wanted and Android Settings when manual policy recovery is available. */
@Composable
internal fun VpnRecovery(
    wanted: Boolean?,
    readiness: ProfileVpnReadiness,
    canRecover: () -> Boolean,
    onRetry: () -> Unit,
    readReadiness: ((Boolean?) -> ProfileVpnReadiness)? = null,
    canManageInAndroidSettings: (() -> Boolean)? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val read = remember(context, readReadiness) { readReadiness ?: ProfileVpnPolicy(context)::readiness }
    var requestingConsent by rememberSaveable { mutableStateOf(false) }

    fun retryAuthorizedVpn() {
        if (read(true) == ProfileVpnReadiness.READY && canRecover()) {
            onRetry()
        }
    }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requestingConsent = false
        if (result.resultCode == Activity.RESULT_OK) retryAuthorizedVpn()
    }

    val recovery = vpnRecoveryAction(wanted, readiness)
    if (recovery == null && canManageInAndroidSettings == null) return

    fun canOpenAndroidUi() = !requestingConsent && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    if (recovery == VpnRecoveryAction.CONSENT_AND_SETTINGS) {
        LinkItem(
            title = stringResource(R.string.vpn_recovery_authorize),
            enabled = !requestingConsent,
            onClick = consentClick@{
                if (!canOpenAndroidUi()) return@consentClick
                val current = read(true)
                if (!canRecover()) return@consentClick
                if (current == ProfileVpnReadiness.READY) {
                    onRetry()
                    return@consentClick
                }
                if (current != ProfileVpnReadiness.NEEDS_AUTHORIZATION) return@consentClick
                val intent = try {
                    VpnController.consentIntent(context)
                } catch (failure: RuntimeException) {
                    showVpnUiFailure(context, R.string.vpn_recovery_authorize_failed, failure)
                    return@consentClick
                }
                if (intent == null) {
                    retryAuthorizedVpn()
                    return@consentClick
                }
                if (!canRecover()) return@consentClick
                try {
                    requestingConsent = true
                    consent.launch(intent)
                } catch (failure: RuntimeException) {
                    requestingConsent = false
                    showVpnUiFailure(context, R.string.vpn_recovery_authorize_failed, failure)
                }
            },
        )
    }
    LinkItem(
        title = stringResource(R.string.vpn_recovery_settings),
        enabled = !requestingConsent,
        onClick = settingsClick@{
            if (!canOpenAndroidUi()) return@settingsClick
            if (canManageInAndroidSettings != null) {
                if (!canManageInAndroidSettings()) return@settingsClick
            } else {
                if (vpnRecoveryAction(wanted, read(wanted)) == null || (wanted == true && !canRecover())) {
                    return@settingsClick
                }
            }
            try {
                AndroidPermissionSettings.VPN.open(context)
            } catch (failure: RuntimeException) {
                showVpnUiFailure(context, R.string.vpn_recovery_settings_failed, failure)
            }
        },
    )
}

private fun showVpnUiFailure(context: Context, message: Int, failure: RuntimeException) {
    Log.w("VpnRecovery", context.getString(message), failure)
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

internal enum class VpnRecoveryAction { CONSENT_AND_SETTINGS, SETTINGS }

internal fun vpnRecoveryAction(wanted: Boolean?, readiness: ProfileVpnReadiness): VpnRecoveryAction? {
    if (wanted == null) return null
    if (!wanted) return when (readiness) {
        ProfileVpnReadiness.NEEDS_CLEAR,
        ProfileVpnReadiness.NEEDS_ADMIN_TO_DISABLE,
        ProfileVpnReadiness.UNAVAILABLE -> VpnRecoveryAction.SETTINGS
        else -> null
    }
    return when (readiness) {
        ProfileVpnReadiness.NEEDS_AUTHORIZATION -> VpnRecoveryAction.CONSENT_AND_SETTINGS
        ProfileVpnReadiness.NEEDS_CONFIGURATION,
        ProfileVpnReadiness.OTHER_PACKAGE,
        ProfileVpnReadiness.UNAVAILABLE -> VpnRecoveryAction.SETTINGS
        else -> null
    }
}
