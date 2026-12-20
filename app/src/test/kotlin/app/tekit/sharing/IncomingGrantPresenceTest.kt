package app.tekit.sharing

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingGrantPresenceTest {
    @Test
    fun watchesForASavedGrantAndReportsWhenItIsCleared() = runBlocking {
        var saved = false
        var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
        val type = SharedPreferences::class.java
        val settings = type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "contains" -> args?.single() == "incoming" && saved
                "registerOnSharedPreferenceChangeListener" -> {
                    listener = args?.single() as SharedPreferences.OnSharedPreferenceChangeListener
                    null
                }
                "unregisterOnSharedPreferenceChangeListener" -> {
                    assertSame(listener, args?.single())
                    listener = null
                    null
                }
                else -> error("Unexpected SharedPreferences call: ${method.name}")
            }
        })
        val states = Channel<Boolean>(Channel.UNLIMITED)
        val observer = launch { incomingGrantPresence(settings).collect { states.send(it) } }
        try {
            withTimeout(1_000L) {
                assertFalse(states.receive())
                saved = true
                requireNotNull(listener).onSharedPreferenceChanged(settings, "incoming")
                assertTrue(states.receive())
                saved = false
                requireNotNull(listener).onSharedPreferenceChanged(settings, "incoming")
                assertFalse(states.receive())
            }
        } finally {
            observer.cancelAndJoin()
        }
        assertNull(listener)

        saved = true
        assertTrue(withTimeout(1_000L) { incomingGrantPresence(settings).first() })
        assertNull(listener)
    }
}
