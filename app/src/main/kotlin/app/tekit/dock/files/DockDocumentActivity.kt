package app.tekit.dock.files

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import app.tekit.DockActivity
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.currentUserId

class DockDocumentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && DockDocument.isView(intent, packageName, currentUserId()) &&
            (application as TekitApplication).role == RuntimeRole.PRIMARY &&
            ManagementAuthority(this).primaryAllowed()
        ) {
            startActivity(Intent(this, DockActivity::class.java).setAction(Intent.ACTION_ASSIST))
        }
        finish()
    }
}
