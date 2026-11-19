package app.tekit

import android.app.Application

class TekitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // cmdsrvpriv may only modify existing files; the capability screen edits this one.
        filesDir.resolve("capability.txt").takeIf { !it.exists() }?.writeText("")
        ProductRuntime.start(this)
    }
}
