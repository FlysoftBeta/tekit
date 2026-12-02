package app.tekit

import android.app.Application

class TekitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // GeckoView (the metacubexd page) runs its GPU, content and crash-helper services in child
        // processes of this package, and each of them creates the Application too. Only the main
        // process holds the teksystemd link, so the runtime and the background tracks stay there;
        // a child process would never see the daemon connect and would drive the activation.
        if (getProcessName() != packageName) return
        ProductRuntime.start(this)
        // onCreate runs on every process start, whatever component triggered it, so this is the one
        // place both background tracks need to be armed: the VPN bring-up and the activation monitor.
        StartupCoordinator.start(this)
        ActivationMonitor.start(this)
    }
}
