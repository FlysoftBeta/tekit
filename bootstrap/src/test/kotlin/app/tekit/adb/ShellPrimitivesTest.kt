package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellPrimitivesTest {
    @Test
    fun shellInstallerAcceptsOnlyValidAndroidUserIds() {
        requireValidUserId(Endpoints.USER_ID)
        requireValidUserId(Endpoints.MAX_USER_ID)
        assertThrows(IllegalArgumentException::class.java) { requireValidUserId(-1) }
        assertThrows(IllegalArgumentException::class.java) { requireValidUserId(Endpoints.MAX_USER_ID + 1) }
    }

    @Test
    fun shellAppOpsTakesTheTargetUserExplicitly() {
        assertExplicitTargetUser(ShellAppOps::class.java, "applyToPrimary")
    }

    private fun assertExplicitTargetUser(type: Class<*>, name: String) {
        val method = type.declaredMethods.single { it.name == name }
        assertEquals(Int::class.javaPrimitiveType, method.parameterTypes.last())
        assertTrue(
            "$name must not have a default target user",
            type.declaredMethods.none { it.name == "$name\$default" },
        )
    }
}
