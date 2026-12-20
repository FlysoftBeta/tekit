package app.tekit.ipc

import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.BuildConfig
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class BridgeProviderInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @Test
    fun appCallerClaimingSystemUidCannotAttachDaemon() {
        assertNotEquals(Endpoints.SYSTEM_UID, Process.myUid())
        assertFalse("The bridge smoke requires no Daemon connection", DaemonRegistry.isConnected())

        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val provider = Uri.parse("content://${Endpoints.BRIDGE_AUTHORITY}")
        val extras = Bundle().apply {
            putBinder(Endpoints.BRIDGE_EXTRA_DAEMON, Binder())
            putInt(Endpoints.BRIDGE_EXTRA_PID, Process.myPid())
            putInt(Endpoints.BRIDGE_EXTRA_UID, Endpoints.SYSTEM_UID)
            putString(Endpoints.BRIDGE_EXTRA_PRODUCT_VERSION, BuildConfig.PRODUCT_VERSION)
        }

        assertThrows(SecurityException::class.java) {
            resolver.call(provider, Endpoints.BRIDGE_METHOD_ATTACH, null, extras)
        }

        assertFalse(DaemonRegistry.isAttaching())
        assertFalse(DaemonRegistry.isConnected())
    }
}
