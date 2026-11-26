package app.tekit

import android.app.Application

class TekitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        StorageMigration.run(this)
        ProductRuntime.start(this)
    }
}
