package app.tekit.state

internal data class SharedPrimaryPreferences(val autoActivation: Boolean, val vpnWanted: Boolean)

internal fun AppState.toSharedPrimaryPreferences(): SharedPrimaryPreferences? {
    if (installerConfigPending) return null
    return SharedPrimaryPreferences(autoActivation = config.autoActivation, vpnWanted = vpnWanted)
}
