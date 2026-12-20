package app.tekit.sharing.testfixture

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.protocol.Endpoints
import app.tekit.sharing.ProfileStatusSharingActivity
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.ui.ManagementUiAuthority
import java.io.File

/** Prepares Primary and opens its status sharing page for the isolated UI test. */
class StatusSharingPrimaryLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(ManagementUiAuthority(this).sharingRole() == RuntimeRole.PRIMARY)
        if (intent.action == OPEN_STATUS_SHARING) {
            startActivity(ProfileStatusSharingActivity.intent(this))
            finish()
            return
        }

        val request = checkNotNull(intent.getStringExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST))
        val storage = createDeviceProtectedStorageContext()
        val store = AppStateStore(File(storage.filesDir, AppStateStore.FILE_NAME))
        val saved = store.loadOrSeed(AppState(vpnWanted = false), requireValid = true)
        check(saved.config.autoActivation && !saved.vpnWanted) { "Expected the saved status sharing test preferences" }
        startActivity(Intent(this, SettingsActivity::class.java)
            .putExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST, request))
        finish()
    }

    private companion object {
        const val OPEN_STATUS_SHARING = "app.tekit.test.OPEN_STATUS_SHARING"
    }
}
