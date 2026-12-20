package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellPrimitivesTest {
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
