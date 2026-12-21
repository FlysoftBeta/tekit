package app.tekit.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.tekit.ManagementAuthority
import app.tekit.R
import app.tekit.protocol.describe
import app.tekit.sharing.PrimaryConnectionActivity
import app.tekit.sharing.PrimarySharingView
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun rememberCompanionConnection(
    snackbarHostState: SnackbarHostState,
): Pair<Boolean, (PrimarySharingView) -> Unit> {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var connecting by rememberSaveable { mutableStateOf(false) }

    val connection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        connecting = false
    }

    val connect: (PrimarySharingView) -> Unit = connect@{ sharing ->
        if (connecting || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@connect
        try {
            if (!canConnectCompanion(ManagementAuthority(context)::primaryAllowed, sharing)) return@connect
            val intent = PrimaryConnectionActivity.connectCompanionIntent(context)
            connecting = true
            connection.launch(intent)
        } catch (failure: RuntimeException) {
            connecting = false
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.status_sharing_launch_failed, failure.describe()))
            }
        }
    }
    return connecting to connect
}

internal fun canConnectCompanion(
    primaryAllowed: () -> Boolean,
    sharing: PrimarySharingView,
): Boolean = sharing == PrimarySharingView.Inactive && primaryAllowed()

/** Checks the grant before opening the handoff while the requesting Settings window is eligible. */
internal suspend fun connectAfterCompanionSetup(
    canConnect: () -> Boolean,
    readSharing: suspend () -> PrimarySharingView,
    connect: (PrimarySharingView) -> Unit,
) {
    if (!canConnect()) return
    val sharing = readSharing()
    coroutineContext.ensureActive()
    if (sharing == PrimarySharingView.Inactive && canConnect()) connect(sharing)
}

@get:StringRes
internal val PrimarySharingView.connectionStatusLabel: Int
    get() = when (this) {
        PrimarySharingView.Unavailable -> R.string.status_sharing_authorization_unavailable
        PrimarySharingView.Inactive -> R.string.status_sharing_unpaired
        PrimarySharingView.Pending -> R.string.status_sharing_waiting
        PrimarySharingView.Shared -> R.string.status_sharing_shared
    }
