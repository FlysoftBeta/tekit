package app.tekit

import android.app.Application
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import app.tekit.vpn.VpnController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class EnvironmentUiState(
    val vpnConsentRequired: Boolean = false,
    val alwaysOnPackage: String? = null,
    val lockdown: Boolean = false,
)

/** Reads the environment facts that live in system settings; the UI owns applying them. */
internal class EnvironmentViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(EnvironmentUiState())
    val state: StateFlow<EnvironmentUiState> = mutableState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        val context = getApplication<Application>()
        val secure = context.contentResolver
        mutableState.value = EnvironmentUiState(
            vpnConsentRequired = VpnController.consentIntent(context) != null,
            alwaysOnPackage = Settings.Secure.getString(secure, ALWAYS_ON_VPN_APP)?.takeIf { it.isNotBlank() },
            lockdown = Settings.Secure.getString(secure, ALWAYS_ON_VPN_LOCKDOWN) == "1",
        )
    }

    private companion object {
        // Hidden framework keys: there is no public Settings.Secure constant on compileSdk 37.
        const val ALWAYS_ON_VPN_APP = "always_on_vpn_app"
        const val ALWAYS_ON_VPN_LOCKDOWN = "always_on_vpn_lockdown"
    }
}
