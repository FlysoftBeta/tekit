package app.tekit.state

import java.io.File
import java.io.IOException

internal data class SharedPrimaryPreferences(val autoActivation: Boolean, val vpnWanted: Boolean)

internal fun AppState.toSharedPrimaryPreferences(): SharedPrimaryPreferences =
    SharedPrimaryPreferences(autoActivation = config.autoActivation, vpnWanted = vpnWanted)

/** Reads preferences from the committed product record. */
internal fun readSavedPrimaryPreferences(file: File): SharedPrimaryPreferences? =
    try {
        AppStateCodec.decodeSharedPreferences(file.readText())
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
