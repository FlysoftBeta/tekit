package app.tekit.dock.files

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import app.tekit.DockActivity
import app.tekit.ManagementAuthority
import app.tekit.ManagementStatusActivity
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.ui.ManagementUiAccess
import app.tekit.ui.managementUiAccess

class DockDocumentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && DockDocument.isView(intent, packageName, currentUserId())) {
            val processRole = (application as TekitApplication).role
            val access = managementUiAccess(RuntimeRole.PRIMARY, processRole) {
                ManagementAuthority(this).resolveRole()
            }
            when (access) {
                ManagementUiAccess.ALLOWED ->
                    startActivity(Intent(this, DockActivity::class.java).setAction(Intent.ACTION_ASSIST))
                ManagementUiAccess.REINSTALL -> ManagementStatusActivity.open(this)
                ManagementUiAccess.CLOSE -> Unit
            }
        }
        finish()
    }
}
