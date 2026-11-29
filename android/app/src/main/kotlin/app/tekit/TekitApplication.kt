package app.tekit

import android.app.Application

class TekitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ProductRuntime.start(this)
        LauncherSync.start(this)
    }
}
