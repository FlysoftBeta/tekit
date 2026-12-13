package app.tekit

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * The plain-View status screen. It only renders [ProductRuntime]'s snapshot and
 * [ActivationController]'s message; it owns no daemon state of its own.
 *
 * The bootstrap or the user starts this activity explicitly, so it has no MAIN/LAUNCHER filter.
 * Every resume tries activation once when auto-activation is enabled, the daemon is missing and the
 * activation service is connected; the automatic path never opens the accessibility settings, and a
 * failure is retried on the next resume, not by a background loop.
 */
class MainActivity : Activity() {
    private lateinit var runtime: ProductRuntime
    private lateinit var statusView: TextView
    private lateinit var activateButton: Button
    private lateinit var repairButton: Button
    private lateinit var versionText: String
    private var autoActivationAttempted = false

    private val runtimeListener = ProductRuntime.Listener { snapshot ->
        runOnUiThread { render(snapshot) }
    }
    private val activationListener = ActivationController.Listener {
        runOnUiThread { render() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = (application as TekitApplication).runtime
        versionText = appVersion()
        statusView = TextView(this).apply {
            textSize = 14f
            setTextIsSelectable(true)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            addView(
                statusView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(16) },
            )
        }
        activateButton = addButton(root, "激活 daemon") {
            ActivationController.activate(this)
        }
        addButton(root, "刷新状态") { runtime.refresh() }
        addButton(root, "打开无障碍设置") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        repairButton = addButton(root, "修复权限") {
            if (!runtime.repairPermissions()) {
                Toast.makeText(this, "daemon 未连接", Toast.LENGTH_SHORT).show()
            }
        }
        setContentView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(root)
            },
        )
    }

    override fun onResume() {
        super.onResume()
        runtime.addListener(runtimeListener)
        ActivationController.addListener(activationListener)
        if (!autoActivationAttempted) {
            autoActivationAttempted = true
            val snapshot = runtime.snapshot
            if (snapshot.state.config.autoActivation &&
                !snapshot.daemonConnected &&
                ActivationController.isAccessibilityConnected()
            ) {
                ActivationController.autoActivate(this)
            }
        }
        render()
    }

    override fun onPause() {
        runtime.removeListener(runtimeListener)
        ActivationController.removeListener(activationListener)
        autoActivationAttempted = false
        super.onPause()
    }

    override fun onDestroy() {
        runtime.removeListener(runtimeListener)
        ActivationController.removeListener(activationListener)
        super.onDestroy()
    }

    private fun render(snapshot: ProductRuntime.Snapshot = runtime.snapshot) {
        val accessibilityManager =
            getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val systemAccessibility = accessibilityManager?.isEnabled == true
        statusView.text = buildString {
            append("无障碍：系统")
                .append(if (systemAccessibility) "已开启" else "未开启")
                .append("；激活服务")
                .append(if (ActivationController.isAccessibilityConnected()) "已连接" else "未连接")
                .append('\n')
            append("daemon：")
                .append(if (snapshot.daemonConnected) "已连接" else "未连接")
                .append('\n')
            append("状态：").append(snapshot.statusText).append('\n')
            snapshot.daemonStatus?.let { status ->
                append("daemon 详情：pid ").append(status.pid)
                    .append("，uid ").append(status.uid)
                    .append("，state ").append(status.state)
                    .append("，版本 ").append(status.daemonVersionCode)
                    .append('\n')
            }
            snapshot.permissions?.let { permissions ->
                append("daemon 权限：无障碍=").append(yesNo(permissions.accessibility))
                    .append("，VPN=").append(yesNo(permissions.vpnAppOp))
                    .append("，always-on=").append(yesNo(permissions.alwaysOnVpn))
                    .append("，lockdown=").append(yesNo(permissions.lockdown))
                    .append('\n')
            }
            append("最后错误：").append(snapshot.lastError ?: "无").append('\n')
            append("激活：").append(ActivationController.message() ?: "空闲").append('\n')
            append("App 版本：").append(versionText)
        }
        activateButton.isEnabled = !snapshot.daemonConnected
        repairButton.isEnabled = snapshot.daemonConnected
    }

    private fun addButton(parent: LinearLayout, label: String, onClick: () -> Unit): Button {
        val button = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }
        parent.addView(
            button,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) },
        )
        return button
    }

    @Suppress("DEPRECATION")
    private fun appVersion(): String {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            packageManager.getPackageInfo(packageName, 0)
        }
        return "${info.versionName ?: "?"} (${info.longVersionCode})"
    }

    private fun yesNo(value: Boolean): String = if (value) "是" else "否"

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
