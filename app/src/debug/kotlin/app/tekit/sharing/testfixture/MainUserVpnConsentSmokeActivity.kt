package app.tekit.sharing.testfixture

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints

/** Supplies an Activity result caller for the ordinary Android VPN confirmation. */
class MainUserVpnConsentSmokeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(isVpnPolicySmokeEmulator() && currentUserId() == Endpoints.USER_ID)
        if (savedInstanceState == null) {
            val consent = checkNotNull(VpnService.prepare(this)) { "The fixture expected a fresh VPN consent dialog" }
            @Suppress("DEPRECATION")
            startActivityForResult(consent, 1)
        }
    }

    @Deprecated("Android 9 fixture result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        finish()
    }
}
