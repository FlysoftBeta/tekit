package app.tekit

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * The launcher entry. It has no window: the managed Primary opens [SettingsActivity], and Companion
 * or Unsupported finishes without opening any page.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if ((application as TekitApplication).role == RuntimeRole.PRIMARY) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        finish()
    }
}
