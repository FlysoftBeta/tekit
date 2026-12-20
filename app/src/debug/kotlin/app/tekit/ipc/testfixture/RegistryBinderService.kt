package app.tekit.ipc.testfixture

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process

abstract class RegistryBinderService(private val processSuffix: String) : Service() {
    override fun onBind(intent: Intent): IBinder = Binder()

    override fun onUnbind(intent: Intent): Boolean {
        // End the fixture process so the remote token reports real Binder death.
        if (Application.getProcessName() == "$packageName$processSuffix") {
            Process.killProcess(Process.myPid())
        }
        return false
    }
}

class FirstRegistryBinderService : RegistryBinderService(":registry_binder_first")

class SecondRegistryBinderService : RegistryBinderService(":registry_binder_second")
