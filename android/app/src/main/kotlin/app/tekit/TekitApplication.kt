package app.tekit

import android.app.Application

class TekitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ProductRuntime.start(this)
        // onCreate runs on every process start, whatever component triggered it, so this is the one
        // place both background tracks need to be armed: the VPN bring-up and the activation monitor.
        StartupCoordinator.start(this)
        ActivationMonitor.start(this)
    }
}
