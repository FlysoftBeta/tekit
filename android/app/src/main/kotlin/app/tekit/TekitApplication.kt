package app.tekit

import android.app.Application

class TekitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ProductRuntime.start(this)
        // The migration reads credential-encrypted files, which only exist after the unlock.
        if (UnlockState.isUnlocked(this)) StorageMigration.run(this)
    }
}
