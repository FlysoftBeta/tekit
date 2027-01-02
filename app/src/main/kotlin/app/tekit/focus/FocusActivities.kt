package app.tekit.focus

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.tekit.AppIdentity
import app.tekit.TekitApplication
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.launch

class FocusPromptActivity : ComponentActivity() {
    private val app get() = application as TekitApplication
    private var target: String? = null
    private var expiry: Long? = null
    private var acknowledged = false
    private var leaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        target = intent.getStringExtra(TARGET)
        expiry = intent.getLongExtra(EXPIRY, -1).takeIf { it >= 0 }
        acknowledged = savedInstanceState?.getBoolean(ACKNOWLEDGED) == true
        val snapshot = app.runtime.snapshot
        val expired = expiry != null && (acknowledged || app.focus.records.value.lease?.deadline == expiry)
        val guarded = target?.let { app.focus.requiresFocus(it, snapshot.state.managedApps) } == true
        if (!snapshot.stateLoaded || snapshot.state.notHydrated || app.focus.active() != null || (!expired && !guarded)) {
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leaveApp()
        })
        setContent {
            TekitTheme {
                val record by app.focus.records.collectAsStateWithLifecycle()
                FocusPrompt(
                    appName = target?.let { focusAppLabel(this, it) },
                    record = record,
                    onBack = ::leaveApp,
                    showStartTitle = expired,
                    onStart = { choice, minutes ->
                        if (app.focus.start(choice, minutes) || app.focus.active() != null) finish()
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) {
            visible = this
            app.runtime.floatingWindows.setFocusPromptVisible(this, true)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val deadline = expiry ?: return
        if (hasFocus && !acknowledged && !isFinishing) {
            acknowledged = true
            app.focus.acknowledgeExpiry(deadline)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(ACKNOWLEDGED, acknowledged)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        super.onStop()
        if (visible === this) visible = null
        if (AppIdentity.isMain(this)) app.runtime.floatingWindows.setFocusPromptVisible(this, false)
        if (!isChangingConfigurations && !isFinishing) finish()
    }

    private fun leaveApp() {
        if (leaving) return
        leaving = true
        val managed = app.runtime.snapshot.state.managedApps
        if (target?.let { app.focus.requiresFocus(it, managed) } != true) {
            finish()
            return
        }
        lifecycleScope.launch {
            val floating = app.runtime.floatingWindows
            val blocked = floating.foregroundPackages.value.filterTo(mutableSetOf()) { app.focus.requiresFocus(it, managed) }
            if (blocked.isNotEmpty()) floating.minimizeForFocus(blocked)
            // Home can start cold. Keep the prompt covering the guarded app until Home stops us.
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            leaving = false
        }
    }

    companion object {
        private const val TARGET = "focus.target"
        private const val EXPIRY = "focus.expiry"
        private const val ACKNOWLEDGED = "focus.acknowledged"
        private var visible: FocusPromptActivity? = null
        internal val isVisible get() = visible != null

        internal fun intent(context: Context, packageName: String?, expiry: Long?) =
            Intent(context, FocusPromptActivity::class.java)
                .putExtra(TARGET, packageName)
                .putExtra(EXPIRY, expiry ?: -1L)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
