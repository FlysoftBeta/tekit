package app.tekit

import app.tekit.bridge.ISystemdService
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The ISystemdService transaction codes follow declaration order, and an App release talks to a
 * daemon of another release during self update: the synchronous `call` and `openTaskSnapshot` of
 * the released App keep their codes; new methods are only appended (docs/upgrade.md).
 */
class BridgeContractTest {
    private fun code(name: String): Int {
        val field = ISystemdService.Stub::class.java.getDeclaredField("TRANSACTION_$name")
        field.isAccessible = true
        return field.getInt(null)
    }

    @Test
    fun `released methods keep their transaction codes`() {
        assertEquals(1, code("call"))
        assertEquals(2, code("openTaskSnapshot"))
    }

    @Test
    fun `appended methods follow in order`() {
        assertEquals(3, code("callAsync"))
        assertEquals(4, code("appListPlan"))
        assertEquals(5, code("appListApply"))
        assertEquals(6, code("updateWrite"))
        assertEquals(7, code("logOpen"))
    }
}
