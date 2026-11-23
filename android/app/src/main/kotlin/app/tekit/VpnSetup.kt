package app.tekit

import android.content.Context
import android.util.Log
import app.tekit.mihomo.MihomoCore
import app.tekit.protocol.AppConfig
import app.tekit.vpn.ProfileStore
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The App-side prerequisites for starting the VPN. Missing ones keep the UI at "未配置". */
internal data class VpnSetup(
    val catalogs: Boolean = false,
    val certificates: Boolean = false,
    val profile: Boolean = false,
    val profileError: String? = null,
) {
    val ready: Boolean get() = catalogs && certificates && profile
}

internal object VpnSetupCheck {
    private const val TAG = "VpnSetup"

    suspend fun check(context: Context, config: AppConfig?): VpnSetup = withContext(Dispatchers.IO) {
        val catalogs = config != null && config.catalogs.isNotEmpty()
        val certificates = config != null && config.mitm.certs.isNotEmpty()
        if (!catalogs || !certificates) {
            return@withContext VpnSetup(catalogs = catalogs, certificates = certificates)
        }
        val store = ProfileStore(context)
        val text = try {
            store.read()
        } catch (failure: IOException) {
            Log.w(TAG, "Could not read the mihomo profile", failure)
            return@withContext VpnSetup(catalogs, certificates, profile = false, profileError = failure.message)
        }
        try {
            val error = MihomoCore.validate(store.homeDir.absolutePath, text)
            VpnSetup(catalogs, certificates, profile = error == null, profileError = error)
        } catch (failure: LinkageError) {
            Log.e(TAG, "Could not load the mihomo kernel", failure)
            VpnSetup(catalogs, certificates, profile = false, profileError = failure.message)
        } catch (failure: RuntimeException) {
            Log.e(TAG, "Could not validate the mihomo profile", failure)
            VpnSetup(catalogs, certificates, profile = false, profileError = failure.message)
        }
    }
}
