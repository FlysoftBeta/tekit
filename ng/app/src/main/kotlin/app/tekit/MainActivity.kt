package app.tekit

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * Companion App entry point. The App is deliberately small: it enables the accessibility service,
 * asks it to start the uid-1000 daemon, and shows the daemon's state. Feature UI can be layered on
 * top of the same binder.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private var autoAttempted = false

    private val render = { renderStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "tekit ng"
            textSize = 24f
            setTextColor(Color.BLACK)
        })
        status = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(20), 0, dp(20))
        }
        root.addView(status)

        root.addView(Button(this).apply {
            text = "激活 daemon"
            setOnClickListener { activate() }
        })
        root.addView(Button(this).apply {
            text = "刷新状态"
            setOnClickListener {
                DaemonRegistry.requestStatus { renderStatus() }
            }
        })
        root.addView(Button(this).apply {
            text = "打开无障碍设置"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })
        root.addView(TextView(this).apply {
            text = "bootstrap：adb install 后，用 adb shell 打开无障碍并启动本页。\n" +
                "激活过程会把 CLASSPATH 指向本 APK，在工程模式 Adb shell 里启动 daemon。"
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, dp(24), 0, 0)
        })

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        DaemonRegistry.addListener(render)
        ActivationController.addListener(render)
        DaemonRegistry.requestStatus()
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
        if (!autoAttempted && accessibilityEnabled() && DaemonRegistry.service() == null) {
            autoAttempted = true
            ActivationController.activate(this)
        }
    }

    override fun onDestroy() {
        DaemonRegistry.removeListener(render)
        ActivationController.removeListener(render)
        super.onDestroy()
    }

    private fun activate() {
        if (!accessibilityEnabled()) {
            status.text = "无障碍服务未开启。先在系统设置中开启 tekit 的工程模式激活服务。"
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        autoAttempted = true
        ActivationController.activate(this)
    }

    private fun renderStatus() {
        val enabled = accessibilityEnabled()
        val daemon = DaemonRegistry.service() != null
        buildString {
            append("无障碍服务：").append(if (enabled) "已开启" else "未开启").append('\n')
            append("daemon：").append(if (daemon) "已连接" else "未连接").append('\n')
            append("激活状态：").append(ActivationController.state).append('\n')
            val statusFrame = DaemonRegistry.lastStatus
            if (statusFrame.isNotBlank()) {
                append('\n').append(describeDaemon(statusFrame))
            }
        }.also { status.text = it }
    }

    private fun describeDaemon(frame: String): String = try {
        val json = JSONObject(frame)
        if (!json.optBoolean("ok")) {
            "daemon 返回错误：" + json.optString("message")
        } else {
            val result = json.optJSONObject("result")
            if (result == null) {
                "daemon 已应答"
            } else {
                buildString {
                    append("uid=").append(result.optInt("uid")).append('\n')
                    append("PackageManager=").append(result.optBoolean("packageManager")).append('\n')
                    append("PackageInstaller=").append(result.optBoolean("packageInstaller"))
                    val self = result.optJSONObject("self")
                    if (self != null) {
                        append('\n').append("self=").append(self.optString("packageName"))
                            .append(' ').append(self.optInt("versionCode"))
                    }
                    val error = result.optString("lastError")
                    if (error.isNotBlank()) append('\n').append("lastError=").append(error)
                }
            }
        }
    } catch (failure: Exception) {
        frame
    }

    private fun accessibilityEnabled(): Boolean = try {
        val enabled = Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        val services = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        enabled == 1 && services.split(':').any {
            it.equals("$packageName/$packageName.EngineerModeActivationService", ignoreCase = true)
        }
    } catch (failure: Exception) {
        false
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
