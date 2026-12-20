package app.tekit.sharing

import android.content.ComponentName
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.sharing.StatusProbeActivity.COLUMNS
import app.tekit.sharing.StatusProbeActivity.FAILURE
import app.tekit.sharing.StatusProbeActivity.FLAGS
import app.tekit.sharing.StatusProbeActivity.PERSISTED_READ
import app.tekit.sharing.StatusProbeActivity.QUERY_DENIED
import app.tekit.sharing.StatusProbeActivity.READ_GRANT
import app.tekit.sharing.StatusProbeActivity.ROW_COUNT
import app.tekit.sharing.StatusProbeActivity.TAKE_READ
import app.tekit.sharing.StatusProbeActivity.TYPES
import app.tekit.sharing.StatusProbeActivity.UID
import app.tekit.sharing.StatusProbeActivity.URI
import app.tekit.sharing.StatusProbeActivity.VALUES
import app.tekit.sharing.StatusProbeActivity.WRITE_GRANT
import app.tekit.sharing.testfixture.StatusGrantLauncherActivity
import app.tekit.state.SharedPrimaryPreferences
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class ProfileStatusSharingInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private lateinit var launcher: StatusGrantLauncherActivity

    @Before
    fun startGrantLauncher() {
        launcher = instrumentation.startActivitySync(
            Intent(app, StatusGrantLauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as StatusGrantLauncherActivity
    }

    @After
    fun finishGrantLauncher() {
        if (::launcher.isInitialized) instrumentation.runOnMainSync { launcher.finish() }
    }

    @Test
    fun productionProviderRejectsForeignCallerEvenWithAnAndroidReadGrant() {
        val uri = preferencesUri("${app.packageName}.status-sharing")
        assertDeniedWithoutGrant(probe(uri))

        try {
            val granted = probe(uri, grant = true, persist = true)
            assertTrue(granted.getBoolean(READ_GRANT))
            assertFalse(granted.getBoolean(WRITE_GRANT))
            assertTrue(granted.getBoolean(PERSISTED_READ))
            assertEquals("Status sharing grant required", granted.getString(QUERY_DENIED))
        } finally {
            app.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Test
    fun androidPersistsOnlyTheIntentUriReadGrantAndRevokesItAtTheSource() {
        // The fixture supplies the Primary row. Both the intent delivery and the grant checks run on Android.
        val authority = "${app.packageName}.status-sharing-fixture"
        val uri = preferencesUri(authority)
        assertDeniedWithoutGrant(probe(uri))

        try {
            val accepted = probe(uri, grant = true, persist = true)
            val grantModeMask = GRANT_FLAGS or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            assertEquals(GRANT_FLAGS, accepted.getInt(FLAGS) and grantModeMask)
            assertReady(accepted)

            val persisted = probe(uri)
            assertEquals(0, persisted.getInt(FLAGS) and grantModeMask)
            assertReady(persisted)
            assertDeniedWithoutGrant(probe(preferencesUri(authority)))
            assertDeniedWithoutGrant(probe(uri.buildUpon().appendPath("extra").build()))
        } finally {
            app.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        assertDeniedWithoutGrant(probe(uri))
    }

    private fun assertReady(result: Bundle) {
        assertTrue(result.getBoolean(READ_GRANT))
        assertFalse(result.getBoolean(WRITE_GRANT))
        assertTrue(result.getBoolean(PERSISTED_READ))
        assertNull(result.getString(QUERY_DENIED))
        assertArrayEquals(arrayOf("auto_activation_preference", "vpn_switch_preference"), result.getStringArray(COLUMNS))
        assertEquals(1, result.getInt(ROW_COUNT))
        assertArrayEquals(intArrayOf(Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_INTEGER), result.getIntArray(TYPES))
        val values = checkNotNull(result.getLongArray(VALUES))
        assertEquals(SharedPrimaryPreferences(true, false), decodeStatusValues(values[0], values[1]))
    }

    private fun assertDeniedWithoutGrant(result: Bundle) {
        assertFalse(result.getBoolean(READ_GRANT))
        assertFalse(result.getBoolean(WRITE_GRANT))
        assertFalse(result.getBoolean(PERSISTED_READ))
        assertNotNull(result.getString(QUERY_DENIED))
        assertNull(result.getStringArray(COLUMNS))
    }

    private fun probe(uri: Uri, grant: Boolean = false, persist: Boolean = false): Bundle {
        val client = instrumentation.context
        val intent = Intent("app.tekit.status.AUTHORIZE_COMPANION", uri)
            .setComponent(ComponentName(client.packageName, StatusProbeActivity::class.java.name))
            .addCategory(Intent.CATEGORY_DEFAULT)
            .putExtra(TAKE_READ, persist)
        if (grant) intent.addFlags(GRANT_FLAGS)

        val received = CompletableFuture<Bundle>()
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync { launcher.launchProbe(intent, received) }
        val result = received.get(10, TimeUnit.SECONDS)
        assertNull(result.getString(FAILURE), result.getString(FAILURE))
        assertEquals(client.applicationInfo.uid, result.getInt(UID))
        assertNotEquals(Process.myUid(), result.getInt(UID))
        assertEquals(uri.toString(), result.getString(URI))
        return result
    }

    private fun preferencesUri(authority: String): Uri = Uri.parse("content://$authority/preferences/10/${UUID.randomUUID()}")

    private companion object {
        const val GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
    }
}
