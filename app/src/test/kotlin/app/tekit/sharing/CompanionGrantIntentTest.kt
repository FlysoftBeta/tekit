package app.tekit.sharing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionGrantIntentTest {
    private val parentForwarder = "com.android.internal.app.ForwardIntentToParent"

    @Test
    fun `the Android parent forwarder may resolve under either profile's system UID`() {
        assertTrue(isCompanionGrantForwarder("android", parentForwarder, 1_000))
        assertTrue(isCompanionGrantForwarder("android", parentForwarder, 1_001_000))
    }

    @Test
    fun `the forwarder requires the Android package, parent direction and system app ID`() {
        assertFalse(isCompanionGrantForwarder("app.tekit", parentForwarder, 1_000))
        assertFalse(isCompanionGrantForwarder("android", "com.android.internal.app.ForwardIntentToManagedProfile", 1_000))
        assertFalse(isCompanionGrantForwarder("android", parentForwarder, 1_010_123))
    }
}
