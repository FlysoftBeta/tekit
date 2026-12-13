package app.tekit

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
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
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The plain-View status screen. It only renders [ProductRuntime]'s snapshot and
 * [ActivationController]'s message; it owns no daemon state of its own.
 *
 * The bootstrap or the user starts this activity explicitly, so it has no MAIN/LAUNCHER filter.
 * Every resume tries activation once when auto-activation is enabled, the daemon is missing and the
 * activation service is connected; the automatic path never opens the accessibility settings, and a
 * failure is retried on the next resume, not by a background loop.
 *
 * APK install and uninstall are user-triggered and run on one IO coroutine; the buttons stay
 * disabled until the operation returns.
 */
class MainActivity : Activity() {
    private lateinit var runtime: ProductRuntime
    private lateinit var statusView: TextView
    private lateinit var activateButton: Button
    private lateinit var repairButton: Button
    private lateinit var installButton: Button
    private lateinit var managedAppsView: LinearLayout
    private lateinit var versionText: String
    private var autoActivationAttempted = false
    private var operationRunning = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
        managedAppsView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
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
        installButton = addButton(root, "安装 APK") { pickApk() }
        root.addView(
            TextView(this).apply {
                text = "托管应用"
                textSize = 16f
                setPadding(0, dp(12), 0, dp(8))
            },
        )
        root.addView(
            managedAppsView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) },
        )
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
        scope.cancel()
        runtime.removeListener(runtimeListener)
        ActivationController.removeListener(activationListener)
        super.onDestroy()
    }

    @Deprecated("The Activity Result API needs AndroidX; this screen is plain View")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_INSTALL_APK || resultCode != RESULT_OK) {
            return
        }
        val uri = data?.data ?: return
        installPickedApk(uri)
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
            append("安装：").append(snapshot.lastInstallMessage ?: "空闲").append('\n')
            append("App 版本：").append(versionText)
        }
        activateButton.isEnabled = !snapshot.daemonConnected
        repairButton.isEnabled = snapshot.daemonConnected
        installButton.isEnabled = snapshot.daemonConnected && !operationRunning
        renderManagedApps(snapshot)
    }

    private fun renderManagedApps(snapshot: ProductRuntime.Snapshot) {
        managedAppsView.removeAllViews()
        val packages = snapshot.state.managedApps
        if (packages.isEmpty()) {
            managedAppsView.addView(
                TextView(this).apply {
                    text = "（无）"
                    textSize = 14f
                },
            )
            return
        }
        packages.forEach { packageName ->
            val info = installedPackage(packageName)
            val label = if (info == null) {
                "$packageName\n未安装"
            } else {
                val name = info.applicationInfo
                    ?.let { packageManager.getApplicationLabel(it).toString() }
                    ?: packageName
                val version = info.versionName?.takeIf { it.isNotBlank() }
                    ?: info.longVersionCode.toString()
                "$name\n$packageName $version"
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(
                TextView(this).apply {
                    text = label
                    textSize = 14f
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(
                Button(this).apply {
                    text = "卸载"
                    isEnabled = snapshot.daemonConnected && !operationRunning
                    setOnClickListener { uninstallPackage(packageName) }
                },
            )
            managedAppsView.addView(row)
        }
    }

    private fun pickApk() {
        if (operationRunning) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/vnd.android.package-archive"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/vnd.android.package-archive",
                    "application/octet-stream",
                ),
            )
        }
        try {
            startActivityForResult(intent, REQUEST_INSTALL_APK)
        } catch (failure: ActivityNotFoundException) {
            Toast.makeText(this, "没有可用的文件选择器", Toast.LENGTH_LONG).show()
        }
    }

    private fun installPickedApk(uri: Uri) {
        if (operationRunning) return
        operationRunning = true
        render()
        scope.launch {
            var picked: File? = null
            try {
                val target = File(cacheDir, "picked-${System.currentTimeMillis()}.apk")
                picked = target
                copyToFile(uri, target)
                val row = runtime.installApk(target)
                toast("已安装 ${row.name}（${row.packageName}）")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                toast("安装失败：${failure.describe()}")
            } finally {
                picked?.delete()
                runOnUiThread {
                    operationRunning = false
                    render()
                }
            }
        }
    }

    private fun uninstallPackage(packageName: String) {
        if (operationRunning) return
        operationRunning = true
        render()
        scope.launch {
            try {
                runtime.uninstall(packageName)
                toast("已卸载 $packageName")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                toast("卸载失败：${failure.describe()}")
            } finally {
                runOnUiThread {
                    operationRunning = false
                    render()
                }
            }
        }
    }

    private fun copyToFile(uri: Uri, target: File) {
        val input = contentResolver.openInputStream(uri)
            ?: throw IOException("无法打开 $uri")
        input.use { source ->
            target.outputStream().use { output -> source.copyTo(output) }
        }
    }

    private fun toast(message: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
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
    private fun installedPackage(packageName: String): PackageInfo? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                packageManager.getPackageInfo(packageName, 0)
            }
        } catch (failure: PackageManager.NameNotFoundException) {
            null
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

    private companion object {
        const val REQUEST_INSTALL_APK = 1001
    }
}
