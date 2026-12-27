package app.tekit

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.tekit.companion.CompanionCommand
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The manual recovery surface of the App's Companion role in its managed profile. It never drives
 * accessibility: the user opens the vendor engineering-mode page and runs the generated script.
 */
class CompanionActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var command: String = ""
    private var requested: IBinder? = null

    private val listener = DaemonRegistry.Listener { daemon ->
        runOnUiThread { onDaemon(daemon) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isCompanion(this)) {
            finish()
            return
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 64, 48, 32)
        }
        root.addView(TextView(this).apply {
            text = "tekit Companion"
            textSize = 26f
        })
        status = TextView(this).apply {
            text = "正在查找 daemon…"
            textSize = 17f
            setPadding(0, 32, 0, 32)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "打开工程模式激活"
            setOnClickListener { openEngineeringMode() }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        if (AppIdentity.isCompanion(this)) DaemonRegistry.addListener(listener)
    }

    override fun onStop() {
        DaemonRegistry.removeListener(listener)
        super.onStop()
    }

    private fun onDaemon(daemon: app.tekit.bridge.IDaemonService?) {
        if (daemon == null) {
            if (requested != null) {
                requested = null
                status.text = "daemon 已断开，请重新打开工程模式激活。"
            } else if (status.text == "正在查找 daemon…") {
                status.text = "未检测到 daemon。请打开工程模式并手动执行命令。"
            }
            return
        }
        val binder = daemon.asBinder()
        if (requested == binder) return
        requested = binder
        status.text = "daemon 已连接，正在开始恢复…"
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                DaemonClient().call(Methods.SystemHydrateMain, Unit, expectedDaemon = daemon)
                runOnUiThread {
                    if (requested == binder) status.text = "恢复已开始，等待 Main 接管 daemon…"
                }
                observeHydration(daemon)
            } catch (failure: RpcException) {
                runOnUiThread {
                    if (requested == binder) {
                        requested = null
                        status.text = "无法开始恢复：${failure.describe()}"
                    }
                }
            } catch (failure: RuntimeException) {
                runOnUiThread {
                    if (requested == binder) {
                        requested = null
                        status.text = "无法开始恢复：${failure.describe()}"
                    }
                }
            }
        }
    }

    private suspend fun observeHydration(daemon: app.tekit.bridge.IDaemonService) {
        val binder = daemon.asBinder()
        while (lifecycleScope.isActive && requested == binder) {
            delay(1_000)
            val hydrated = try {
                DaemonClient().call(Methods.SystemHydration, Unit, expectedDaemon = daemon)
            } catch (failure: RpcException) {
                if (failure.code == ErrorCode.PERMISSION_DENIED ||
                    failure.code == ErrorCode.DISCONNECTED
                ) {
                    runOnUiThread {
                        if (requested == binder) {
                            requested = null
                            status.text = "Main 已接管 daemon，恢复流程由 daemon 接续完成。"
                        }
                    }
                    return
                }
                continue
            } catch (_: RuntimeException) {
                continue
            }
            if (hydrated.state.name == "DEHYDRATED") {
                runOnUiThread {
                    if (requested == binder) {
                        status.text = "上次恢复没有完成，正在重试…"
                    }
                }
                delay(1_500)
                try {
                    if (requested == binder) {
                        DaemonClient().call(Methods.SystemHydrateMain, Unit, expectedDaemon = daemon)
                    }
                } catch (failure: RpcException) {
                    if (failure.code == ErrorCode.DISCONNECTED) return
                } catch (_: RuntimeException) {
                    // The status call on the next iteration reports a released session.
                }
                continue
            }
            runOnUiThread {
                if (requested == binder) {
                    status.text = when (hydrated.state.name) {
                        "HYDRATED" -> "恢复完成。"
                        "HYDRATING" -> "正在恢复 Main…"
                        else -> "等待 daemon 完成恢复…"
                    }
                }
            }
        }
    }

    private fun openEngineeringMode() {
        val directory = getExternalFilesDir(null)
        if (directory == null) {
            status.text = "无法取得外部文件目录。"
            return
        }
        val file = File(directory, CompanionCommand.SCRIPT_NAME)
        try {
            val sourceDir = applicationInfo.sourceDir
            file.writeText(CompanionCommand.script(sourceDir, AppIdentity.currentUserId()))
            file.setReadable(true, false)
            command = CompanionCommand.command(file.absolutePath)
        } catch (failure: RuntimeException) {
            status.text = "无法生成恢复脚本：${failure.describe()}"
            return
        }
        status.text = "请在工程模式的 Adb shell 中手动执行：\n$command\n\n执行后返回本页等待 daemon 连接。"
        val intent = Intent().setComponent(
            ComponentName(Endpoints.ENGINEER_MODE_PACKAGE, Endpoints.ENGINEER_MODE_ACTIVITY),
        )
        try {
            startActivity(intent)
        } catch (failure: RuntimeException) {
            status.text = "无法打开工程模式：${failure.describe()}"
        }
    }
}
