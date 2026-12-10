package app.tekit

import android.app.Application
import app.tekit.dock.DockController
import app.tekit.install.SelfUpdate
import app.tekit.state.ActivationMonitor
import app.tekit.state.ProductRuntime
import app.tekit.state.StartupCoordinator

class TekitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // GeckoView (the metacubexd page) runs its GPU, content and crash-helper services in child
        // processes of this package, and each of them creates the Application too. Only the main
        // process holds the teksystemd link, so the runtime and the background tracks stay there;
        // a child process would never see the daemon connect and would drive the activation.
        if (getProcessName() != packageName) return
        ProductRuntime.start(this)
        SelfUpdate.start(this)
        // onCreate runs on every process start, whatever component triggered it, so this is the one
        // place to arm the background tracks: the VPN bring-up, the activation monitor and the dock.
        StartupCoordinator.start(this)
        ActivationMonitor.start(this)
        DockController.start(this)
    }
}
