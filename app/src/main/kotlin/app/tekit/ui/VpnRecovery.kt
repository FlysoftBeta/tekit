package app.tekit.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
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
import app.tekit.ManagementAuthority
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnStartupPolicy
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun localVpnReadiness(wanted: Boolean?): ProfileVpnReadiness {
    val context = LocalContext.current
    val readiness by produceState(ProfileVpnReadiness.UNAVAILABLE, context, wanted) {
        val policy = ProfileVpnPolicy(context)
        while (true) {
            value = withContext(Dispatchers.IO) { policy.readiness(wanted) }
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

/** Offers Android recovery actions for the local VPN while the current intent is on. */
@Composable
internal fun VpnRecovery(wanted: Boolean?, readiness: ProfileVpnReadiness, onRetry: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = remember(context) { ProfileVpnPolicy(context) }
    val authority = remember(context) { ManagementAuthority(context) }
    var requestingConsent by rememberSaveable { mutableStateOf(false) }

    fun retryAuthorizedVpn() {
        if (policy.readiness(wanted = true) == ProfileVpnReadiness.READY && recoveryAllowed(context, authority)) {
            onRetry()
        }
    }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requestingConsent = false
        if (result.resultCode == Activity.RESULT_OK) retryAuthorizedVpn()
    }

    val recovery = vpnRecoveryAction(wanted, readiness) ?: return

    fun canOpenAndroidUi() = !requestingConsent && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    if (recovery == VpnRecoveryAction.CONSENT_AND_SETTINGS) {
        LinkItem(
            title = stringResource(R.string.vpn_recovery_authorize),
            enabled = !requestingConsent,
            onClick = consentClick@{
                if (!canOpenAndroidUi()) return@consentClick
                val current = policy.readiness(wanted = true)
                if (!recoveryAllowed(context, authority)) return@consentClick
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
                if (!recoveryAllowed(context, authority)) return@consentClick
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
            if (vpnRecoveryAction(true, policy.readiness(wanted = true)) == null ||
                !recoveryAllowed(context, authority)
            ) return@settingsClick
            try {
                context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            } catch (failure: RuntimeException) {
                showVpnUiFailure(context, R.string.vpn_recovery_settings_failed, failure)
            }
        },
    )
}

private fun recoveryAllowed(context: Context, authority: ManagementAuthority): Boolean {
    val app = context.applicationContext as TekitApplication
    return when (app.role) {
        RuntimeRole.PRIMARY -> authority.primaryAllowed() && app.primaryRuntime.configLoaded &&
            app.primaryRuntime.state.vpnWanted
        RuntimeRole.COMPANION -> authority.companionAllowed() &&
            app.companionRuntime?.liveConnection()?.canApplyVpnIntent(true) == true
        RuntimeRole.UNSUPPORTED -> false
    }
}

private fun showVpnUiFailure(context: Context, message: Int, failure: RuntimeException) {
    Log.w("VpnRecovery", context.getString(message), failure)
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

internal enum class VpnRecoveryAction { CONSENT_AND_SETTINGS, SETTINGS }

internal fun vpnRecoveryAction(wanted: Boolean?, readiness: ProfileVpnReadiness): VpnRecoveryAction? {
    if (wanted != true) return null
    return when (readiness) {
        ProfileVpnReadiness.NEEDS_AUTHORIZATION -> VpnRecoveryAction.CONSENT_AND_SETTINGS
        ProfileVpnReadiness.NEEDS_CONFIGURATION,
        ProfileVpnReadiness.OTHER_PACKAGE,
        ProfileVpnReadiness.UNAVAILABLE -> VpnRecoveryAction.SETTINGS
        else -> null
    }
}
