package app.tekit

import android.app.Application
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.vpn.VpnController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class EnvironmentUiState(
    val vpnConsentRequired: Boolean = false,
    val alwaysOnPackage: String? = null,
    val lockdown: Boolean = false,
    val vpnSetup: VpnSetup? = null,
)

/** Reads the environment facts that live in system settings and the VPN prerequisites. */
internal class EnvironmentViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(EnvironmentUiState())
    val state: StateFlow<EnvironmentUiState> = mutableState.asStateFlow()
    private var refreshing = false
    private var refreshPending = false

    init {
        refresh()
        viewModelScope.launch {
            ProductRuntime.config.collect { refresh() }
        }
    }

    fun refresh() {
        if (refreshing) {
            refreshPending = true
            return
        }
        refreshing = true
        val context = getApplication<Application>()
        viewModelScope.launch {
            try {
                mutableState.value = withContext(Dispatchers.IO) {
                    EnvironmentUiState(
                        vpnConsentRequired = VpnController.consentIntent(context) != null,
                        alwaysOnPackage = readSecure(context, ALWAYS_ON_VPN_APP)?.takeIf { it.isNotBlank() },
                        lockdown = readSecure(context, ALWAYS_ON_VPN_LOCKDOWN) == "1",
                        vpnSetup = VpnSetupCheck.check(context, ProductRuntime.config.value),
                    )
                }
            } finally {
                refreshing = false
                if (refreshPending) {
                    refreshPending = false
                    refresh()
                }
            }
        }
    }

    private companion object {
        // Hidden framework keys: there is no public Settings.Secure constant on compileSdk 37.
        const val ALWAYS_ON_VPN_APP = "always_on_vpn_app"
        const val ALWAYS_ON_VPN_LOCKDOWN = "always_on_vpn_lockdown"

        /** Hidden keys are not readable on newer Android versions; treat them as unset. */
        fun readSecure(context: android.content.Context, key: String): String? = try {
            Settings.Secure.getString(context.contentResolver, key)
        } catch (failure: SecurityException) {
            null
        }
    }
}
