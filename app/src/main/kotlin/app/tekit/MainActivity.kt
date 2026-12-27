package app.tekit

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * The launcher entry. It has no window: it opens [DockActivity] and finishes, so the dock is what a
 * tap on the tekit icon shows.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        startActivity(
            Intent(this, DockActivity::class.java)
                .setAction(Intent.ACTION_ASSIST)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }
}
