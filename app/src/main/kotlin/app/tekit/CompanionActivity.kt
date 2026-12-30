package app.tekit

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.tekit.bridge.IDaemonService
import app.tekit.client.DaemonAbsenceConfirmation
import app.tekit.client.DaemonPresence
import app.tekit.companion.CompanionActivation
import app.tekit.companion.CompanionCommand
import app.tekit.protocol.Endpoints
import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods
import app.tekit.protocol.describe
import app.tekit.ui.TekitTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

private data class CompanionState(
    val presence: DaemonPresence? = null,
    val attached: Boolean = false,
    val hydration: HydrationState? = null,
    val showTouchPrompt: Boolean = false,
    val statusError: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val command: String? = null,
)

/**
 * Compose recovery surface of the Companion role in its managed profile. The daemon exposes a
 * second AppSession to this Role even while Main is running, so the page can show the real
 * hydration state and only the action that state allows.
 */
class CompanionActivity : ComponentActivity() {
    private val state = MutableStateFlow(CompanionState())
    private val client = DaemonClient()
    private var statusPeer: IDaemonService? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isCompanion(this)) {
            finish()
            return
        }
        updateTouchPrompt(intent)
        setContent {
            TekitTheme {
                val current by state.collectAsStateWithLifecycle()
                CompanionScreen(
                    state = current,
                    onHydrate = ::requestHydrate,
                    onEngineeringMode = ::openEngineeringMode,
                )
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { observeDaemon() }
        }
        lifecycleScope.launch {
            CompanionActivation.copiedCommand.collect { command ->
                state.update { it.copy(command = command) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateTouchPrompt(intent)
    }

    private fun updateTouchPrompt(intent: Intent) {
        state.update {
            it.copy(showTouchPrompt = intent.getBooleanExtra(Endpoints.EXTRA_COMPANION_TOUCH_PROMPT, false))
        }
    }

    private suspend fun observeDaemon() {
        callbackFlow {
            val listener = DaemonRegistry.Listener { trySend(Unit) }
            DaemonRegistry.addListener(listener)
            awaitClose { DaemonRegistry.removeListener(listener) }
        }.map { DaemonRegistry.daemon() }
            .distinctUntilChangedBy { it?.asBinder() }
            .collectLatest { daemon ->
                statusPeer = null
                if (daemon != null) CompanionActivation.copiedCommand.value = null
                state.update {
                    it.copy(
                        presence = if (daemon == null) null else DaemonPresence.PRESENT,
                        attached = daemon != null,
                        hydration = null,
                        statusError = null,
                        busy = false,
                        error = if (daemon == null) it.error else null,
                    )
                }
                if (daemon == null) observePresence() else observeHydration(daemon)
            }
    }

    private suspend fun observePresence() {
        val absence = DaemonAbsenceConfirmation()
        while (currentCoroutineContext().isActive) {
            val probed = withContext(Dispatchers.IO) { DaemonPresence.probe() }
            if (DaemonRegistry.isConnected()) return
            val presence = if (DaemonRegistry.isAttaching()) DaemonPresence.PRESENT else probed
            val absent = absence.isConfirmed(presence, SystemClock.elapsedRealtime())
            state.update {
                it.copy(presence = presence.takeUnless { it == DaemonPresence.ABSENT && !absent })
            }
            delay(STATUS_POLL_MS)
        }
    }

    private suspend fun observeHydration(daemon: IDaemonService) {
        val binder = daemon.asBinder()
        var failedSince: Long? = null
        while (currentCoroutineContext().isActive) {
            val status = try {
                client.call(Methods.SystemHydration, Unit, STATUS_TIMEOUT_MS, expectedDaemon = daemon)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (DaemonRegistry.daemon()?.asBinder() != binder) return
                statusPeer = null
                val now = SystemClock.elapsedRealtime()
                val since = failedSince ?: now.also { failedSince = it }
                state.update {
                    it.copy(
                        hydration = null,
                        statusError = if (now - since >= STATUS_ERROR_GRACE_MS) failure.describe() else null,
                    )
                }
                delay(STATUS_POLL_MS)
                continue
            }
            if (DaemonRegistry.daemon()?.asBinder() != binder) return
            failedSince = null
            statusPeer = daemon
            if (status.state != HydrationState.HYDRATING) {
                intent.removeExtra(Endpoints.EXTRA_COMPANION_TOUCH_PROMPT)
            }
            state.update {
                it.copy(
                    hydration = status.state,
                    showTouchPrompt = it.showTouchPrompt && status.state == HydrationState.HYDRATING,
                    statusError = null,
                )
            }
            delay(STATUS_POLL_MS)
        }
    }

    private fun requestHydrate() {
        val daemon = statusPeer ?: return
        val binder = daemon.asBinder()
        if (DaemonRegistry.daemon()?.asBinder() != binder) return
        if (state.value.busy || state.value.hydration != HydrationState.DEHYDRATED) return
        state.update { it.copy(busy = true, error = null) }
        lifecycleScope.launch {
            val error = try {
                client.call(Methods.SystemHydrateMain, Unit, expectedDaemon = daemon)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                "无法开始恢复：${failure.describe()}"
            }
            if (DaemonRegistry.daemon()?.asBinder() != binder) return@launch
            state.update {
                val hydration = it.hydration.takeUnless { current -> error == null && current == HydrationState.DEHYDRATED }
                it.copy(busy = false, error = error, hydration = hydration)
            }
        }
    }

    private fun openEngineeringMode() {
        if (state.value.presence != DaemonPresence.ABSENT) return
        lifecycleScope.launch {
            val presence = withContext(Dispatchers.IO) { DaemonPresence.probe() }
            if (presence == DaemonPresence.ABSENT && !DaemonRegistry.isConnected() && !DaemonRegistry.isAttaching()) {
                launchEngineeringMode()
            }
        }
    }

    private fun launchEngineeringMode() {
        val directory = getExternalFilesDir(null)
        if (directory == null) {
            state.update { it.copy(error = "无法取得外部文件目录。") }
            return
        }
        val companionUserId = AppIdentity.currentUserId()
        val token = UUID.randomUUID().toString().replace("-", "")
        val command = try {
            CompanionActivation.writeStageTwo(this, directory)
            val tokenFile = File(directory, CompanionCommand.TOKEN_FILE_NAME)
            tokenFile.writeText(token)
            tokenFile.setReadable(true, false)
            val ready = File(directory, CompanionCommand.READY_FILE_NAME).absolutePath
            val script = File(directory, CompanionCommand.SCRIPT_NAME)
            script.writeText(CompanionCommand.stageOne(companionUserId, ready, token))
            script.setReadable(true, false)
            CompanionCommand.command(script.absolutePath)
        } catch (failure: RuntimeException) {
            state.update { it.copy(error = "无法生成恢复脚本：${failure.describe()}") }
            return
        }
        CompanionActivation.copyCommand(this, command)
        state.update { it.copy(command = command, error = null) }
        try {
            startActivity(
                Intent().setComponent(
                    ComponentName(Endpoints.ENGINEER_MODE_PACKAGE, Endpoints.ENGINEER_MODE_ACTIVITY),
                ),
            )
        } catch (failure: RuntimeException) {
            state.update { it.copy(error = "无法打开工程模式：${failure.describe()}") }
        }
    }

    private companion object {
        const val STATUS_POLL_MS = 1_000L
        const val STATUS_TIMEOUT_MS = 3_000L
        const val STATUS_ERROR_GRACE_MS = 3_000L
    }
}

@Composable
private fun CompanionScreen(
    state: CompanionState,
    onHydrate: () -> Unit,
    onEngineeringMode: () -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Text("tekit Companion", style = MaterialTheme.typography.headlineMedium)
            val headline = when {
                state.hydration == HydrationState.HYDRATED -> "tekit 正在运行"
                state.hydration == HydrationState.DEHYDRATED -> "tekit 已暂停"
                state.hydration == HydrationState.HYDRATING -> "正在恢复…"
                state.hydration == HydrationState.DEHYDRATING -> "正在暂停…"
                state.statusError != null -> "无法读取 tekit 状态，正在重试…"
                state.attached -> "daemon 已连接，正在读取 tekit 状态…"
                state.presence == DaemonPresence.PRESENT -> "daemon 正在运行，正在等待连接…"
                state.presence == DaemonPresence.ABSENT -> "未检测到 daemon"
                state.presence == DaemonPresence.UNKNOWN -> "无法确认 daemon 状态，正在重试…"
                else -> "正在查找 daemon…"
            }
            Text(headline, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            if (state.hydration == HydrationState.DEHYDRATED) {
                Button(
                    onClick = onHydrate,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.busy) "正在恢复…" else "恢复 tekit")
                }
            }
            if (state.showTouchPrompt && state.hydration == HydrationState.HYDRATING) {
                Text("请触摸屏幕")
            }
            if (state.presence == DaemonPresence.ABSENT) {
                Button(onClick = onEngineeringMode, modifier = Modifier.fillMaxWidth()) {
                    Text("打开工程模式激活")
                }
            }
            state.command?.takeIf { state.presence == DaemonPresence.ABSENT }?.let { command ->
                Text(
                    text = "已复制激活命令。请在工程模式的 Adb shell 中手动执行：\n$command\n" +
                        "执行后会复制下一阶段命令并打开主用户的工程模式，在那里再次粘贴并执行即可。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            (state.error ?: state.statusError)?.let { error ->
                Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
