package app.tekit.companion.activation

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationAttemptsInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val storage = instrumentation.targetContext.createDeviceProtectedStorageContext()
    private val preferencesName = "activation-attempts-${UUID.randomUUID()}"
    private val preferences = storage.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    @After
    fun deleteTestPreferences() {
        storage.deleteSharedPreferences(preferencesName)
    }

    @Test
    fun savedMarkBlocksAnotherAttemptForTheSamePeriod() {
        val context = AttemptContext(preferences)
        assertFalse(ActivationAttempts.attempted(context))
        assertTrue(ActivationAttempts.mark(context))
        assertTrue(ActivationAttempts.attempted(context))
    }

    @Test
    fun unreadableOrInvalidMarkBlocksActivation() {
        val context = AttemptContext(preferences)
        assertFalse(ActivationAttempts.attempted(context))

        assertTrue(preferences.edit().putInt("attemptedPeriod", 1).commit())
        assertTrue(ActivationAttempts.attempted(context))

        for (invalid in listOf("invalid", "-1:100", "1:-1", "00:1", "1:2:3")) {
            assertTrue(preferences.edit().putString("attemptedPeriod", invalid).commit())
            assertTrue(ActivationAttempts.attempted(context))
        }
    }

    @Test
    fun missingPackageInfoBlocksActivation() {
        val context = object : AttemptContext(preferences) {
            override fun getPackageName(): String = "app.tekit.nonexistent.activation.test"
        }
        assertTrue(ActivationAttempts.attempted(context))
        assertFalse(ActivationAttempts.mark(context))
        assertTrue(preferences.all.isEmpty())
    }

    @Test
    fun settingsAccessFailureBlocksActivation() {
        val context = object : AttemptContext(preferences) {
            override fun getContentResolver(): ContentResolver = throw SecurityException("settings unavailable")
        }
        assertTrue(ActivationAttempts.attempted(context))
        assertFalse(ActivationAttempts.mark(context))
        assertTrue(preferences.all.isEmpty())
    }

    @Test
    fun deviceProtectedStorageFailureBlocksActivation() {
        val context = object : AttemptContext(preferences) {
            override fun createDeviceProtectedStorageContext(): Context =
                throw IllegalStateException("device-protected storage unavailable")
        }
        assertTrue(ActivationAttempts.attempted(context))
        assertFalse(ActivationAttempts.mark(context))
        assertTrue(preferences.all.isEmpty())
    }

    @Test
    fun failedCommitCannotAuthorizeActivation() {
        var commits = 0
        val failingPreferences = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean {
                        commits++
                        return false
                    }
                }
            }
        }

        assertFalse(ActivationAttempts.mark(AttemptContext(failingPreferences)))
        assertEquals(1, commits)
    }

    private open class AttemptContext(private val preferences: SharedPreferences) :
        ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun createDeviceProtectedStorageContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences
    }
}
