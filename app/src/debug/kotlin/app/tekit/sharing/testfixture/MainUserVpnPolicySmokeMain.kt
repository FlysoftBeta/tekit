package app.tekit.sharing.testfixture

import android.os.IBinder
import android.os.Process
import app.tekit.protocol.Endpoints

/** Stands in for Android VPN Settings on the disposable Android 9 emulator. */
object MainUserVpnPolicySmokeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        check(isVpnPolicySmokeEmulator() && Process.myUid() == Endpoints.SYSTEM_UID)
        val action = args.single()
        require(action == "read" || action == "enable" || action == "clear")

        val binder = checkNotNull(Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "connectivity"))
        val manager = Class.forName("android.net.IConnectivityManager")
        val connectivity = Class.forName("android.net.IConnectivityManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val read = manager.getMethod("getAlwaysOnVpnPackage", Int::class.javaPrimitiveType)
        val selected = read.invoke(connectivity, Endpoints.USER_ID)
        if (action != "read") {
            val enabling = action == "enable"
            check(if (enabling) selected == null else selected == Endpoints.APP_PACKAGE) {
                "Unexpected Main User Always-on VPN provider: $selected"
            }
            val expected = if (enabling) Endpoints.APP_PACKAGE else null
            val set = manager.getMethod(
                "setAlwaysOnVpnPackage", Int::class.javaPrimitiveType, String::class.java, Boolean::class.javaPrimitiveType,
            )
            check(set.invoke(connectivity, Endpoints.USER_ID, expected, enabling) == true)
            check(read.invoke(connectivity, Endpoints.USER_ID) == expected)
        }
        println("TEKIT_MAIN_VPN_POLICY selected=${read.invoke(connectivity, Endpoints.USER_ID)}")
    }
}
