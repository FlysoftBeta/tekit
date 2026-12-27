package app.tekit.daemon

import app.tekit.protocol.AppRole
import app.tekit.protocol.Methods
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoleAccessTest {
    @Test
    fun mainKeepsItsNormalSurfaceButCannotUseTheCompanionTrigger() {
        assertTrue(RoleAccess.allows(AppRole.MAIN, Methods.SystemPolicy.name))
        assertTrue(RoleAccess.allows(AppRole.MAIN, Methods.SystemDehydrate.name))
        assertFalse(RoleAccess.allows(AppRole.MAIN, Methods.SystemHydrateMain.name))
    }

    @Test
    fun companionCanOnlyReadStatusAndTriggerMainHydration() {
        assertTrue(RoleAccess.allows(AppRole.COMPANION, Methods.SystemHello.name))
        assertTrue(RoleAccess.allows(AppRole.COMPANION, Methods.SystemStatus.name))
        assertTrue(RoleAccess.allows(AppRole.COMPANION, Methods.SystemHydration.name))
        assertTrue(RoleAccess.allows(AppRole.COMPANION, Methods.SystemHydrateMain.name))
        assertFalse(RoleAccess.allows(AppRole.COMPANION, Methods.SystemPolicy.name))
        assertFalse(RoleAccess.allows(AppRole.COMPANION, Methods.SystemDehydrate.name))
        assertFalse(RoleAccess.allows(AppRole.COMPANION, Methods.SystemHydrateApply.name))
        assertFalse(RoleAccess.allows(AppRole.COMPANION, Methods.MdmInstall.name))
    }
}
