package app.tekit.focus

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.AppIdentity
import app.tekit.TekitApplication
import app.tekit.ui.TekitTheme

class FocusPromptActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = intent.getStringExtra(TARGET)
        if (!AppIdentity.isMain(this) || target == null) {
            finish()
            return
        }
        val app = application as TekitApplication
        if (!app.focus.records.value.enabled || app.focus.active() != null ||
            target !in app.focus.records.value.selected || target !in app.runtime.snapshot.state.managedApps ||
            app.runtime.snapshot.state.notHydrated
        ) {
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
                    appName = focusAppLabel(this, target),
                    record = record,
                    onBack = ::leaveApp,
                    onStart = { choice, minutes ->
                        if (app.focus.start(choice, minutes) || app.focus.active() != null) finish()
                    },
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !isFinishing) finish()
    }

    private fun leaveApp() {
        startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    companion object {
        private const val TARGET = "focus.target"

        internal fun intent(context: Context, packageName: String) =
            Intent(context, FocusPromptActivity::class.java)
                .putExtra(TARGET, packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}

class FocusDashboardActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                FocusDashboard((application as TekitApplication).focus, onBack = ::finish)
            }
        }
    }
}
