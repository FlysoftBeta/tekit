package app.tekit

import android.app.Activity
import android.os.Bundle

/** Starts the app process when Android resolves the temporary hydration assistant. */
class HydrationAssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
