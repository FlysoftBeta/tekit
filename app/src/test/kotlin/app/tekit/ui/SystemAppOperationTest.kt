package app.tekit.ui

import app.tekit.R
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemAppOperationTest {
    @Test
    fun `unconfirmed results use the action's unconfirmed message`() {
        assertEquals(R.string.msg_system_app_install_unconfirmed, SystemAppOperation.INSTALL.failureMessage(true))
        assertEquals(R.string.msg_system_app_update_unconfirmed, SystemAppOperation.UPDATE.failureMessage(true))
        assertEquals(R.string.msg_system_app_uninstall_unconfirmed, SystemAppOperation.UNINSTALL.failureMessage(true))
    }

    @Test
    fun `failed results use the action's failure message`() {
        assertEquals(R.string.msg_system_app_install_failed, SystemAppOperation.INSTALL.failureMessage(false))
        assertEquals(R.string.msg_system_app_update_failed, SystemAppOperation.UPDATE.failureMessage(false))
        assertEquals(R.string.msg_system_app_uninstall_failed, SystemAppOperation.UNINSTALL.failureMessage(false))
    }
}
