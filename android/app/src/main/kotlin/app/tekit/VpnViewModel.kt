package app.tekit

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.AlwaysOnVpn
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.vpn.AppFilterMode
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnSettings
import app.tekit.vpn.VpnSettingsStore
import app.tekit.vpn.VpnState
import java.io.IOException
import java.text.Collator
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class PackageList { APP_FILTER, LOCKDOWN }

internal enum class VpnCommand { START, STOP, RESTART }

internal data class LauncherApp(val packageName: String, val label: String, val icon: ImageBitmap)

internal data class PackagePicker(val target: PackageList, val query: String = "")

internal data class AlwaysOnState(
    val current: AlwaysOnVpn? = null,
    val lockdown: Boolean = false,
    val allowlist: List<String> = emptyList(),
    val action: ActionState = ActionState.Idle,
)

internal data class ProfileDocument(val saved: String, val draft: String = saved) {
    val hasChanges: Boolean get() = draft != saved
}

internal data class VpnUiState(
    val settings: VpnSettings? = null,
    val settingsAction: ActionState = ActionState.Running,
    val vpnAction: ActionState = ActionState.Idle,
    val launcherApps: List<LauncherApp> = emptyList(),
    val launcherAction: ActionState = ActionState.Running,
    val picker: PackagePicker? = null,
    val alwaysOn: AlwaysOnState = AlwaysOnState(),
    val profile: ProfileDocument? = null,
    val profileAction: ActionState = ActionState.Running,
)

internal class VpnViewModel(private val application: Application) : AndroidViewModel(application) {
    private val settingsStore by lazy { VpnSettingsStore(application) }
    private val profileStore by lazy { ProfileStore(application) }
    private val mutableState = MutableStateFlow(VpnUiState())
    val state: StateFlow<VpnUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                val settings = localCall { withContext(Dispatchers.IO) { settingsStore.read() } }
                mutableState.update { it.copy(settings = settings, settingsAction = ActionState.Idle) }
            } catch (error: RpcException) {
                mutableState.update { it.copy(settingsAction = ActionState.Failed(error.toError())) }
            }
        }
        viewModelScope.launch {
            try {
                val apps = localCall { withContext(Dispatchers.IO) { readLauncherApps() } }
                mutableState.update { it.copy(launcherApps = apps, launcherAction = ActionState.Idle) }
            } catch (error: RpcException) {
                mutableState.update { it.copy(launcherAction = ActionState.Failed(error.toError())) }
            }
        }
        loadProfile()
    }

    fun changeVpn(command: VpnCommand) {
        if (state.value.vpnAction == ActionState.Running) return
        mutableState.update { it.copy(vpnAction = ActionState.Running) }
        viewModelScope.launch {
            val result = try {
                localCall {
                    if (command != VpnCommand.START && VpnController.state.value is VpnState.Running) {
                        VpnController.stop(application)
                        VpnController.state.first { it == VpnState.Stopped || it is VpnState.Failed }
                    }
                    if (command != VpnCommand.STOP) VpnController.start(application)
                }
                ActionState.Idle
            } catch (error: RpcException) {
                ActionState.Failed(error.toError())
            }
            mutableState.update { it.copy(vpnAction = result) }
        }
    }

    fun setFilterMode(mode: AppFilterMode) {
        val settings = state.value.settings ?: return
        saveSettings(settings.copy(mode = mode))
    }

    fun openPicker(target: PackageList) {
        mutableState.update { it.copy(picker = PackagePicker(target)) }
    }

    fun closePicker() {
        mutableState.update { it.copy(picker = null) }
    }

    fun searchApps(query: String) {
        mutableState.update { it.copy(picker = it.picker?.copy(query = query)) }
    }

    fun togglePackage(target: PackageList, packageName: String) {
        val ui = state.value
        when (target) {
            PackageList.APP_FILTER -> {
                val settings = ui.settings ?: return
                saveSettings(settings.copy(packages = settings.packages.toggled(packageName)))
            }
            PackageList.LOCKDOWN -> {
                if (ui.alwaysOn.action == ActionState.Running) return
                val updated = ui.alwaysOn.copy(allowlist = ui.alwaysOn.allowlist.toggled(packageName))
                mutableState.update { it.copy(alwaysOn = updated) }
            }
        }
    }

    private fun saveSettings(settings: VpnSettings) {
        val ui = state.value
        if (ui.settingsAction == ActionState.Running || settings == ui.settings) return
        mutableState.update { it.copy(settingsAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                localCall { withContext(Dispatchers.IO) { settingsStore.save(settings) } }
                mutableState.update { it.copy(settings = settings, settingsAction = ActionState.Idle) }
            } catch (error: RpcException) {
                mutableState.update { it.copy(settingsAction = ActionState.Failed(error.toError())) }
            }
        }
    }

    fun loadAlwaysOnOnce() {
        val alwaysOn = state.value.alwaysOn
        if (alwaysOn.current == null && alwaysOn.action == ActionState.Idle) refreshAlwaysOn()
    }

    fun refreshAlwaysOn() = runAlwaysOn {
        EngConnection.call(Methods.EngGetAlwaysOnVpn, Unit)
    }

    fun setLockdown(lockdown: Boolean) {
        mutableState.update {
            if (it.alwaysOn.action == ActionState.Running) it
            else it.copy(alwaysOn = it.alwaysOn.copy(lockdown = lockdown))
        }
    }

    fun enableAlwaysOn() {
        val draft = state.value.alwaysOn
        val value = AlwaysOnVpn(Endpoints.APP_PACKAGE, draft.lockdown, draft.allowlist)
        runAlwaysOn(R.string.vpn_always_on_enabled) {
            EngConnection.call(Methods.EngSetAlwaysOnVpn, value)
            value
        }
    }

    fun disableAlwaysOn() {
        val value = AlwaysOnVpn(null, false, emptyList())
        runAlwaysOn(R.string.vpn_always_on_disabled) {
            EngConnection.call(Methods.EngSetAlwaysOnVpn, value)
            value
        }
    }

    private fun runAlwaysOn(@StringRes success: Int? = null, operation: suspend () -> AlwaysOnVpn) {
        if (state.value.alwaysOn.action == ActionState.Running) return
        mutableState.update { it.copy(alwaysOn = it.alwaysOn.copy(action = ActionState.Running)) }
        viewModelScope.launch {
            try {
                val value = operation()
                val action = if (success == null) ActionState.Idle
                else ActionState.Succeeded(application.getString(success))
                val updated = AlwaysOnState(
                    current = value,
                    lockdown = value.lockdown,
                    allowlist = value.lockdownAllowlist,
                    action = action,
                )
                mutableState.update { it.copy(alwaysOn = updated) }
            } catch (error: RpcException) {
                val failure = ActionState.Failed(error.toError())
                mutableState.update { it.copy(alwaysOn = it.alwaysOn.copy(action = failure)) }
            }
        }
    }

    fun openProfile() {
        if (state.value.profileAction != ActionState.Running) loadProfile()
    }

    fun editProfile(text: String) {
        mutableState.update {
            if (it.profileAction == ActionState.Running) it
            else it.copy(profile = it.profile?.copy(draft = text))
        }
    }

    fun saveProfile() {
        val ui = state.value
        val document = ui.profile ?: return
        if (ui.profileAction == ActionState.Running) return
        mutableState.update { it.copy(profileAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                val wasRunning = VpnController.state.value is VpnState.Running
                val message = localCall { VpnController.saveProfile(application, document.draft) }
                val (saved, action) = if (message == null) {
                    val result = if (wasRunning) R.string.vpn_profile_reloaded else R.string.vpn_profile_saved
                    document.draft to ActionState.Succeeded(application.getString(result))
                } else {
                    // A reload error can arrive after the validated profile was written.
                    val onDisk = try {
                        readProfile()
                    } catch (error: RpcException) {
                        Log.w(TAG, "Could not read the profile after a save error", error)
                        document.saved
                    }
                    onDisk to ActionState.Failed(RpcException(ErrorCode.INTERNAL, message).toError())
                }
                mutableState.update {
                    it.copy(profile = ProfileDocument(saved, document.draft), profileAction = action)
                }
            } catch (error: RpcException) {
                mutableState.update { it.copy(profileAction = ActionState.Failed(error.toError())) }
            }
        }
    }

    fun acknowledgeProfileSave() {
        mutableState.update {
            if (it.profileAction is ActionState.Succeeded) {
                it.copy(profileAction = ActionState.Idle)
            } else {
                it
            }
        }
    }

    private fun loadProfile() {
        mutableState.update { it.copy(profile = null, profileAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                val text = readProfile()
                mutableState.update { it.copy(profile = ProfileDocument(text), profileAction = ActionState.Idle) }
            } catch (error: RpcException) {
                mutableState.update { it.copy(profileAction = ActionState.Failed(error.toError())) }
            }
        }
    }

    private suspend fun readProfile(): String = localCall {
        withContext(Dispatchers.IO) { profileStore.read() }
    }

    private fun readLauncherApps(): List<LauncherApp> {
        val manager = application.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val collator = Collator.getInstance()
        return manager.queryIntentActivities(launcherIntent, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .map {
                LauncherApp(
                    packageName = it.packageName,
                    label = it.loadLabel(manager).toString(),
                    icon = it.loadIcon(manager).toBitmap(width = 96, height = 96).asImageBitmap(),
                )
            }
            .sortedWith(compareBy(collator) { it.label })
    }

    private companion object {
        const val TAG = "VpnViewModel"
    }
}

private fun List<String>.toggled(packageName: String): List<String> =
    if (packageName in this) this - packageName else this + packageName

private suspend fun <T> localCall(operation: suspend () -> T): T = try {
    operation()
} catch (error: CancellationException) {
    throw error
} catch (error: IOException) {
    throw RpcException(ErrorCode.IO_ERROR, error.message ?: error.javaClass.simpleName, error)
} catch (error: IllegalStateException) {
    throw RpcException(ErrorCode.INTERNAL, error.message ?: error.javaClass.simpleName, error)
} catch (error: SecurityException) {
    throw RpcException(ErrorCode.PERMISSION_DENIED, error.message ?: error.javaClass.simpleName, error)
} catch (error: LinkageError) {
    throw RpcException(ErrorCode.INTERNAL, error.message ?: error.javaClass.simpleName, error)
}
