package app.tekit.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import app.tekit.R
import app.tekit.primary.PrimaryCompanionConnection
import app.tekit.protocol.describe
import kotlinx.coroutines.launch

@Composable
internal fun rememberCompanionConnection(snackbarHostState: SnackbarHostState): Pair<Boolean, () -> Unit> {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var connecting by rememberSaveable { mutableStateOf(false) }
    var statusShared by rememberSaveable { mutableStateOf<Boolean?>(null) }

    fun launchFailed(@StringRes message: Int, failure: RuntimeException) {
        connecting = false
        scope.launch {
            snackbarHostState.showSnackbar(context.getString(message, failure.describe()))
        }
    }

    val vpnAuthorization = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        connecting = false
    }
    val statusSharing = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        statusShared = result.resultCode == Activity.RESULT_OK
    }
    LaunchedEffect(lifecycle, statusShared) {
        val shared = statusShared ?: return@LaunchedEffect
        lifecycle.withResumed {
            statusShared = null
            try {
                val authorization = PrimaryCompanionConnection.afterStatusSharing(context, shared)
                if (authorization == null) connecting = false else vpnAuthorization.launch(authorization)
            } catch (failure: RuntimeException) {
                launchFailed(R.string.vpn_pair_failed, failure)
            }
        }
    }

    val connect: () -> Unit = connect@{
        if (connecting || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@connect
        try {
            val sharing = PrimaryCompanionConnection.start(context) ?: return@connect
            connecting = true
            statusSharing.launch(sharing)
        } catch (failure: RuntimeException) {
            launchFailed(R.string.status_sharing_launch_failed, failure)
        }
    }
    return connecting to connect
}
