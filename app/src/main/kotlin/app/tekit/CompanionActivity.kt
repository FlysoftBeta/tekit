package app.tekit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.tekit.bridge.IDaemonService
import app.tekit.companion.CompanionCommand
import app.tekit.protocol.Endpoints
import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.ui.TekitTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

private data class CompanionState(
    val initialized: Boolean = false,
    val daemonConnected: Boolean = false,
    val hydration: HydrationState? = null,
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
    private var daemon: IDaemonService? = null
    private var observation: Job? = null

    private val listener = DaemonRegistry.Listener { daemon ->
        runOnUiThread { onDaemonChanged(daemon) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isCompanion(this)) {
            finish()
            return
        }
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
    }

    override fun onStart() {
        super.onStart()
        if (AppIdentity.isCompanion(this)) DaemonRegistry.addListener(listener)
    }

    override fun onStop() {
        DaemonRegistry.removeListener(listener)
        observation?.cancel()
        observation = null
        super.onStop()
    }

    private fun onDaemonChanged(daemon: IDaemonService?) {
        if (!AppIdentity.isCompanion(this)) return
        this.daemon = daemon
        observation?.cancel()
        observation = null
        if (daemon == null) {
            state.update {
                it.copy(
                    initialized = true,
                    daemonConnected = false,
                    hydration = null,
                    busy = false,
                )
            }
            return
        }
        state.update {
            it.copy(
                initialized = true,
                daemonConnected = true,
                hydration = null,
                error = null,
                command = null,
            )
        }
        observation = lifecycleScope.launch {
            observeHydration(daemon)
        }
    }

    private suspend fun observeHydration(daemon: IDaemonService) {
        val binder = daemon.asBinder()
        while (lifecycleScope.isActive) {
            val status = try {
                DaemonClient().call(Methods.SystemHydration, Unit, expectedDaemon = daemon)
            } catch (failure: RpcException) {
                if (failure.code == app.tekit.protocol.ErrorCode.DISCONNECTED ||
                    failure.code == app.tekit.protocol.ErrorCode.PERMISSION_DENIED
                ) {
                    return
                }
                delay(1_000)
                continue
            } catch (_: RuntimeException) {
                delay(1_000)
                continue
            }
            withContext(Dispatchers.Main.immediate) {
                if (this@CompanionActivity.daemon?.asBinder() != binder) return@withContext
                state.update {
                    it.copy(
                        daemonConnected = true,
                        hydration = status.state,
                        initialized = true,
                    )
                }
            }
            delay(1_000)
        }
    }

    private fun requestHydrate() {
        val daemon = daemon ?: return
        if (state.value.busy || state.value.hydration != HydrationState.DEHYDRATED) return
        state.update { it.copy(busy = true, error = null) }
        lifecycleScope.launch(Dispatchers.IO) {
            val error = try {
                DaemonClient().call(Methods.SystemHydrateMain, Unit, expectedDaemon = daemon)
                null
            } catch (failure: RpcException) {
                "无法开始复水：${failure.describe()}"
            } catch (failure: RuntimeException) {
                "无法开始复水：${failure.describe()}"
            }
            state.update { it.copy(busy = false, error = error) }
        }
    }

    private fun openEngineeringMode() {
        val directory = getExternalFilesDir(null)
        if (directory == null) {
            state.update { it.copy(error = "无法取得外部文件目录。") }
            return
        }
        val file = File(directory, CompanionCommand.SCRIPT_NAME)
        val command = try {
            file.writeText(CompanionCommand.script(applicationInfo.sourceDir, AppIdentity.currentUserId()))
            file.setReadable(true, false)
            CompanionCommand.command(file.absolutePath)
        } catch (failure: RuntimeException) {
            state.update { it.copy(error = "无法生成恢复脚本：${failure.describe()}") }
            return
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("tekit Companion", command))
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
            val (headline, detail) = when {
                !state.initialized -> "正在查找 daemon…" to "读取当前运行状态"
                !state.daemonConnected -> "未检测到 daemon" to "打开工程模式并手动执行启动命令"
                state.hydration == null -> "daemon 已连接" to "正在读取 hydrate 状态…"
                state.hydration == HydrationState.HYDRATED ->
                    "tekit 已复水" to "Main 正在运行，无需恢复。"
                state.hydration == HydrationState.DEHYDRATED ->
                    "tekit 已脱水" to "点击下方按钮开始复水。"
                state.hydration == HydrationState.HYDRATING ->
                    "正在复水…" to "等待 daemon 恢复 Main。"
                else -> "正在脱水…" to "等待当前操作完成。"
            }
            Text(headline, style = MaterialTheme.typography.titleLarge)
            Text(detail, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            if (state.daemonConnected && state.hydration == HydrationState.DEHYDRATED) {
                Button(
                    onClick = onHydrate,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.busy) "正在开始…" else "开始复水")
                }
            }
            if (state.initialized && !state.daemonConnected) {
                Button(onClick = onEngineeringMode, modifier = Modifier.fillMaxWidth()) {
                    Text("打开工程模式激活")
                }
            }
            state.command?.let { command ->
                Text(
                    text = "已复制启动命令。请在工程模式的 Adb shell 中手动执行：\n$command",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.error?.let { error ->
                Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
