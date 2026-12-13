package app.tekit

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnState
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * The plain-View status, network, apps and system screen. It only renders [ProductRuntime]'s snapshot
 * and [ActivationController]'s message; it owns no daemon state of its own.
 *
 * The network section mirrors [ProductRuntime.vpnState] and [ProductRuntime.kernelReload] on a
 * Main-dispatcher scope that lives with this activity, asks [ProductRuntime] to start, stop and
 * reload the VPN, and owns the system consent request.
 *
 * The bootstrap or the user starts this activity explicitly, so it has no MAIN/LAUNCHER filter.
 * Every resume tries activation once when auto-activation is enabled, the daemon is missing and the
 * activation service is connected; the automatic path never opens the accessibility settings, and a
 * failure is retried on the next resume, not by a background loop.
 *
 * APK install, self update and teardown are user-triggered and run on one IO coroutine; the buttons
 * stay disabled until the operation returns. A self update and a successful teardown are allowed to
 * kill this process (the package is replaced or uninstalled), so their callbacks are not assumed to
 * arrive. Policy toggles persist through [ProductRuntime.updateConfig] and are pushed to a live
 * daemon; density changes are a ten-second trial that the dialog confirms or cancels, and
 * [onDestroy] cancels a trial that is still open.
 */
class MainActivity : Activity() {
    private lateinit var runtime: ProductRuntime
    private lateinit var statusView: TextView
    private lateinit var activateButton: Button
    private lateinit var repairButton: Button
    private lateinit var installButton: Button
    private lateinit var updateButton: Button
    private lateinit var teardownButton: Button
    private lateinit var managedAppsView: LinearLayout
    private lateinit var alwaysRunAppsView: LinearLayout
    private lateinit var usbDebuggingCheck: CheckBox
    private lateinit var documentsUiCheck: CheckBox
    private lateinit var bluetoothCheck: CheckBox
    private lateinit var vpnConsentCheck: CheckBox
    private lateinit var updateView: TextView
    private lateinit var teardownView: TextView
    private lateinit var densityPercentView: TextView
    private lateinit var densityMinusButton: Button
    private lateinit var densityPlusButton: Button
    private lateinit var densityApplyButton: Button
    private lateinit var stopDaemonButton: Button
    private lateinit var vpnStatusView: TextView
    private lateinit var vpnStartButton: Button
    private lateinit var vpnStopButton: Button
    private lateinit var vpnReloadButton: Button
    private var vpnState: VpnState = VpnState.Stopped
    private var kernelReload: KernelReloadState = KernelReloadState.Idle
    private lateinit var versionText: String
    private var autoActivationAttempted = false
    private var operationRunning = false
    private var teardownRunning = false
    private var densityBaseline: Int? = null
    private var densityPercent: Int? = null
    private var densityBaselineRequested = false
    private var densityUnavailable = false
    private var displayTrialOpen = false
    private var displayTrialPrevious: Int? = null
    private var displayDialog: AlertDialog? = null
    private var displayCountdown: CountDownTimer? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vpnScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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
        alwaysRunAppsView = LinearLayout(this).apply {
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
        installButton = addButton(root, "安装 APK") { pickApk(REQUEST_INSTALL_APK) }
        addSectionTitle(root, "托管应用")
        root.addView(
            managedAppsView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) },
        )
        addNetworkSection(root)
        addSystemSection(root)
        setContentView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(root)
            },
        )
        collectVpnState()
    }

    override fun onResume() {
        super.onResume()
        if (!displayTrialOpen) {
            densityBaselineRequested = false
        }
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
        displayCountdown?.cancel()
        displayCountdown = null
        displayDialog?.setOnDismissListener(null)
        displayDialog?.dismiss()
        displayDialog = null
        if (displayTrialOpen) {
            displayTrialOpen = false
            displayTrialPrevious = null
            runtime.cancelDisplayTrial()
        }
        scope.cancel()
        vpnScope.cancel()
        runtime.removeListener(runtimeListener)
        ActivationController.removeListener(activationListener)
        super.onDestroy()
    }

    @Deprecated("The Activity Result API needs AndroidX; this screen is plain View")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN_CONSENT) {
            if (resultCode == RESULT_OK) {
                runtime.startVpn()
            } else {
                toast("未授予 VPN 权限")
            }
            return
        }
        if (resultCode != RESULT_OK) {
            return
        }
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_INSTALL_APK -> installPickedApk(uri)
            REQUEST_UPDATE_APK -> updatePickedApk(uri)
        }
    }

    private fun collectVpnState() {
        vpnScope.launch {
            runtime.vpnState.collect { state ->
                vpnState = state
                renderVpn()
            }
        }
        vpnScope.launch {
            runtime.kernelReload.collect { state ->
                kernelReload = state
                renderVpn()
            }
        }
        renderVpn()
    }

    private fun addNetworkSection(root: LinearLayout) {
        addSectionTitle(root, "网络")
        vpnStatusView = plainText("")
        root.addView(
            vpnStatusView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) },
        )
        vpnStartButton = addButton(root, "启动 VPN") { requestStartVpn() }
        vpnStopButton = addButton(root, "停止 VPN") { runtime.stopVpn() }
        vpnReloadButton = addButton(root, "重新加载内核") { runtime.reloadVpn() }
    }

    /**
     * Asks the system for VPN consent first; only its absence means the App may start the service
     * directly. A cancelled or denied dialog leaves the VPN stopped.
     */
    private fun requestStartVpn() {
        if (vpnState is VpnState.Starting || vpnState is VpnState.Running) return
        val consent = VpnService.prepare(this)
        if (consent == null) {
            runtime.startVpn()
            return
        }
        try {
            startActivityForResult(consent, REQUEST_VPN_CONSENT)
        } catch (failure: ActivityNotFoundException) {
            toast("没有可用的 VPN 授权界面")
        }
    }

    private fun renderVpn() {
        vpnStatusView.text = buildString {
            append("VPN：").append(vpnStateLabel(vpnState)).append('\n')
            append("内核：").append(kernelReloadLabel(kernelReload))
        }
        val active = vpnState is VpnState.Starting || vpnState is VpnState.Running
        vpnStartButton.isEnabled = !active
        vpnStopButton.isEnabled = active
        vpnReloadButton.isEnabled =
            vpnState is VpnState.Running && kernelReload !is KernelReloadState.Running
    }

    private fun addSystemSection(root: LinearLayout) {
        addSectionTitle(root, "系统")
        usbDebuggingCheck = addCheckBox(root, "USB 调试")
        documentsUiCheck = addCheckBox(root, "允许 DocumentsUI")
        bluetoothCheck = addCheckBox(root, "允许蓝牙")
        vpnConsentCheck = addCheckBox(root, "阻止 VPN 确认框")

        addSectionTitle(root, "始终运行的应用")
        root.addView(
            alwaysRunAppsView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) },
        )

        addSectionTitle(root, "缩放倍数")
        val densityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        densityMinusButton = Button(this).apply {
            text = "-5%"
            setOnClickListener { adjustDensityPercent(-DENSITY_STEP) }
        }
        densityPercentView = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
        }
        densityPlusButton = Button(this).apply {
            text = "+5%"
            setOnClickListener { adjustDensityPercent(DENSITY_STEP) }
        }
        densityRow.addView(densityMinusButton)
        densityRow.addView(
            densityPercentView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        densityRow.addView(densityPlusButton)
        root.addView(
            densityRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        densityApplyButton = addButton(root, "应用") { applyDensity() }
        stopDaemonButton = addButton(root, "停止 Daemon") { confirmStopDaemon() }

        addSectionTitle(root, "自更新")
        updateView = plainText("").also { view ->
            root.addView(
                view,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(4) },
            )
        }
        updateButton = addButton(root, "安装更新包") { pickApk(REQUEST_UPDATE_APK) }

        addSectionTitle(root, "teardown")
        teardownView = plainText("").also { view ->
            root.addView(
                view,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(4) },
            )
        }
        teardownButton = addButton(root, "卸载 tekit") { confirmTeardown() }
        teardownButton.setTextColor(Color.RED)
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
        updateButton.isEnabled = snapshot.daemonConnected && !operationRunning
        teardownButton.isEnabled = snapshot.daemonConnected && !operationRunning
        updateView.text = updateText(snapshot)
        teardownView.text =
            if (teardownRunning) "正在卸载" else snapshot.lastTeardownMessage ?: "空闲"
        renderManagedApps(snapshot)
        renderPolicy(snapshot)
        renderAlwaysRunApps(snapshot)
        renderDensity(snapshot)
    }

    /**
     * The update phase and target are persisted; the message adds the current run or the reason a
     * recovered update failed.
     */
    private fun updateText(snapshot: ProductRuntime.Snapshot): String {
        val update = snapshot.state.update
        val phase =
            when (update.phase) {
                UpdatePhase.IDLE -> "空闲"
                UpdatePhase.INSTALLING -> "正在安装（目标版本 ${update.targetVersionCode}）"
                UpdatePhase.INSTALLED ->
                    "已安装（目标版本 ${update.targetVersionCode}），等待 daemon 重启"
                UpdatePhase.COMPLETE -> "已完成（版本 ${update.targetVersionCode}）"
                UpdatePhase.FAILED -> "失败（目标版本 ${update.targetVersionCode}）"
            }
        val note =
            snapshot.lastUpdateMessage?.takeIf { it.isNotBlank() }
                ?: update.detail?.takeIf { it.isNotBlank() }
        return buildString {
            append("更新：").append(phase)
            note?.let { append('\n').append(it) }
        }
    }

    private fun renderManagedApps(snapshot: ProductRuntime.Snapshot) {
        managedAppsView.removeAllViews()
        val packages = snapshot.state.managedApps
        if (packages.isEmpty()) {
            managedAppsView.addView(plainText("（无）"))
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

    private fun renderPolicy(snapshot: ProductRuntime.Snapshot) {
        val config = snapshot.state.config
        bindCheckBox(usbDebuggingCheck, config.usbDebugging) { checked ->
            updateConfig { it.copy(usbDebugging = checked) }
        }
        bindCheckBox(documentsUiCheck, config.allowDocumentsUi) { checked ->
            updateConfig { it.copy(allowDocumentsUi = checked) }
        }
        bindCheckBox(bluetoothCheck, config.allowBluetooth) { checked ->
            updateConfig { it.copy(allowBluetooth = checked) }
        }
        bindCheckBox(vpnConsentCheck, config.blockVpnConsent) { checked ->
            updateConfig { it.copy(blockVpnConsent = checked) }
        }
    }

    private fun renderAlwaysRunApps(snapshot: ProductRuntime.Snapshot) {
        alwaysRunAppsView.removeAllViews()
        val packages = snapshot.state.managedApps
        if (packages.isEmpty()) {
            alwaysRunAppsView.addView(plainText("（无）"))
            return
        }
        val alwaysRun = snapshot.state.config.alwaysRunApps.toSet()
        packages.forEach { packageName ->
            val checkBox = CheckBox(this).apply {
                text = "${appName(packageName)}\n$packageName"
                textSize = 14f
                isChecked = packageName in alwaysRun
                setOnCheckedChangeListener { _, checked ->
                    updateConfig { config ->
                        val next = if (checked) {
                            if (packageName in config.alwaysRunApps) {
                                config.alwaysRunApps
                            } else {
                                config.alwaysRunApps + packageName
                            }
                        } else {
                            config.alwaysRunApps.filterNot { it == packageName }
                        }
                        config.copy(alwaysRunApps = next)
                    }
                }
            }
            alwaysRunAppsView.addView(
                checkBox,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun renderDensity(snapshot: ProductRuntime.Snapshot) {
        if (!snapshot.daemonConnected) {
            densityBaselineRequested = false
            densityBaseline = null
            densityPercent = null
            densityUnavailable = false
        } else if (!densityBaselineRequested) {
            densityBaselineRequested = true
            densityUnavailable = false
            scope.launch { fetchDensityBaseline() }
        }
        updateDensityViews(snapshot.daemonConnected)
    }

    private suspend fun fetchDensityBaseline() {
        val baseline = runtime.displayBaseline()
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (baseline != null) {
                densityBaseline = baseline
                densityPercent =
                    DensityPercent.percentOf(baseline, resources.displayMetrics.densityDpi)
            } else {
                densityUnavailable = true
            }
            updateDensityViews()
        }
    }

    private fun updateDensityViews(connected: Boolean = runtime.daemonConnected) {
        val percent = densityPercent
        val locked = operationRunning || displayTrialOpen
        densityPercentView.text = when {
            percent != null -> "$percent%"
            densityUnavailable -> "暂不可用"
            connected -> "…"
            else -> "—"
        }
        densityMinusButton.isEnabled =
            !locked && percent != null && percent > DensityPercent.MIN
        densityPlusButton.isEnabled =
            !locked && percent != null && percent < DensityPercent.MAX
        densityApplyButton.isEnabled = connected && !locked && (percent != null || densityUnavailable)
        stopDaemonButton.isEnabled = connected && !locked
    }

    private fun adjustDensityPercent(delta: Int) {
        if (operationRunning || displayTrialOpen) return
        val current = densityPercent ?: return
        densityPercent = DensityPercent.clamp(current + delta)
        updateDensityViews()
    }

    private fun applyDensity() {
        if (operationRunning || displayTrialOpen) return
        val selectedPercent = densityPercent
        val deviceDensity = resources.displayMetrics.densityDpi
        operationRunning = true
        updateDensityViews()
        scope.launch {
            var errorMessage: String? = null
            var target = 0
            var percent = DensityPercent.DEFAULT
            var baseline: Int? = null
            var previous: Int? = null
            try {
                val measured = runtime.displayBaseline()
                baseline = measured
                if (measured == null) {
                    errorMessage = runtime.lastError ?: ProductRuntime.NEEDS_DAEMON
                } else {
                    val chosen = selectedPercent
                        ?: DensityPercent.percentOf(measured, deviceDensity)
                    percent = chosen
                    target = DensityPercent.targetDensity(measured, chosen)
                    previous = runtime.displayTry(target)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                errorMessage = error.message ?: "调整显示密度失败"
            }
            val failure = errorMessage
            val measuredBaseline = baseline
            val previousDensity = previous
            runOnUiThread {
                operationRunning = false
                if (measuredBaseline != null) {
                    densityBaseline = measuredBaseline
                    densityUnavailable = false
                } else {
                    densityUnavailable = true
                }
                if (isFinishing || isDestroyed) {
                    if (previousDensity != null) runtime.cancelDisplayTrial()
                    return@runOnUiThread
                }
                if (failure != null || previousDensity == null) {
                    toast(failure ?: "调整显示密度失败")
                } else {
                    densityPercent = percent
                    displayTrialOpen = true
                    displayTrialPrevious = previousDensity
                    showTrialDialog(target, percent)
                }
                updateDensityViews()
            }
        }
    }

    private fun showTrialDialog(target: Int, percent: Int) {
        displayCountdown?.cancel()
        displayCountdown = null
        displayDialog?.setOnDismissListener(null)
        displayDialog?.dismiss()
        displayDialog = null

        val dialog = AlertDialog.Builder(this)
            .setTitle("10 秒内确认")
            .setMessage(trialMessage(target, percent, TRIAL_SECONDS))
            .setPositiveButton("确认") { _, _ -> confirmTrial(percent) }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener { onTrialDialogDismissed() }
        dialog.show()
        displayDialog = dialog
        displayCountdown = object : CountDownTimer(TRIAL_MILLIS, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                val seconds = ((millisUntilFinished + 999) / 1_000).toInt()
                if (dialog.isShowing) {
                    dialog.setMessage(trialMessage(target, percent, seconds))
                }
            }

            override fun onFinish() {
                if (dialog.isShowing) dialog.dismiss()
            }
        }.start()
    }

    private fun confirmTrial(percent: Int) {
        if (!displayTrialOpen) return
        displayTrialOpen = false
        val previous = displayTrialPrevious
        displayTrialPrevious = null
        displayCountdown?.cancel()
        displayCountdown = null
        scope.launch {
            try {
                runtime.displayConfirm()
                runOnUiThread {
                    densityPercent = percent
                    updateDensityViews()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                runOnUiThread {
                    val baseline = densityBaseline
                    if (baseline != null && previous != null) {
                        densityPercent = DensityPercent.percentOf(baseline, previous)
                    }
                    updateDensityViews()
                }
                toast(error.message ?: "确认显示密度失败")
            }
        }
        updateDensityViews()
    }

    private fun onTrialDialogDismissed() {
        displayDialog = null
        if (!displayTrialOpen) return
        displayTrialOpen = false
        val previous = displayTrialPrevious
        displayTrialPrevious = null
        displayCountdown?.cancel()
        displayCountdown = null
        scope.launch {
            try {
                runtime.displayCancel()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast(error.message ?: "取消显示密度调整失败")
            }
            runOnUiThread {
                val baseline = densityBaseline
                if (baseline != null && previous != null) {
                    densityPercent = DensityPercent.percentOf(baseline, previous)
                }
                updateDensityViews()
            }
        }
        updateDensityViews()
    }

    private fun trialMessage(target: Int, percent: Int, seconds: Int): String =
        "显示密度已临时调整为 $target dpi（$percent%）。\n$seconds 秒内确认，否则自动恢复。"

    private fun confirmStopDaemon() {
        if (operationRunning || displayTrialOpen) return
        AlertDialog.Builder(this)
            .setTitle("停止 Daemon")
            .setMessage("停止后需要重新激活才能继续使用 daemon。确定停止？")
            .setPositiveButton("停止") { _, _ -> stopDaemon() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun stopDaemon() {
        if (operationRunning) return
        operationRunning = true
        updateDensityViews()
        scope.launch {
            try {
                runtime.stopDaemon()
                toast("daemon 已停止")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast(error.message ?: "停止 daemon 失败")
            } finally {
                runOnUiThread {
                    operationRunning = false
                    if (!isFinishing && !isDestroyed) render()
                }
            }
        }
    }

    private fun updateConfig(block: (AppConfig) -> AppConfig) {
        scope.launch {
            try {
                runtime.updateConfig(block)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast(error.message ?: "保存配置失败")
            }
        }
    }

    private fun bindCheckBox(
        checkBox: CheckBox,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
    ) {
        checkBox.setOnCheckedChangeListener(null)
        checkBox.isChecked = checked
        checkBox.setOnCheckedChangeListener { _, value -> onChange(value) }
    }

    private fun pickApk(requestCode: Int) {
        if (operationRunning) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = APK_MIME
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(APK_MIME, "application/octet-stream"),
            )
        }
        try {
            startActivityForResult(intent, requestCode)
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

    /**
     * Copies the chosen update APK into the cache and runs the self update.
     *
     * The package replacement may kill this process before the daemon replies, so this callback is
     * not guaranteed to run to completion; the persisted update record is the recovery point.
     */
    private fun updatePickedApk(uri: Uri) {
        if (operationRunning) return
        operationRunning = true
        render()
        toast("正在安装更新…")
        scope.launch {
            var picked: File? = null
            try {
                val target = File(cacheDir, "update-${System.currentTimeMillis()}.apk")
                picked = target
                copyToFile(uri, target)
                val status = runtime.updateSelf(target)
                toast(
                    "更新：${status.detail ?: updatePhaseLabel(status.phase)}" +
                        "（目标版本 ${status.targetVersionCode}）",
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RpcException) {
                val prefix = if (failure.code.mayHaveExecuted) "更新结果未知" else "更新失败"
                toast("$prefix：${failure.describe()}")
            } catch (failure: Exception) {
                toast("更新失败：${failure.describe()}")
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

    /**
     * Confirms the destructive teardown: the steps the daemon will run and the packages it removes
     * are listed before anything is sent.
     */
    private fun confirmTeardown() {
        if (operationRunning) return
        if (!runtime.daemonConnected) {
            toast("daemon 未连接，无法卸载")
            return
        }
        val steps = TeardownStep.entries.joinToString("\n") { "• ${teardownStepLabel(it)}" }
        val managed = runtime.state.managedApps
        val apps = if (managed.isEmpty()) "（无）" else managed.joinToString("\n") { "• $it" }
        AlertDialog.Builder(this)
            .setTitle("卸载 tekit")
            .setMessage(
                "将执行以下步骤：\n$steps\n\n托管应用：\n$apps\n\n" +
                    "tekit 会移除自己的设置与 MDM 行，然后卸载自身。此操作不可撤销，确定继续？",
            )
            .setPositiveButton("卸载") { _, _ -> runTeardown() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runTeardown() {
        if (operationRunning) return
        operationRunning = true
        teardownRunning = true
        render()
        toast("正在卸载")
        scope.launch {
            var result: TeardownResult? = null
            try {
                result = runtime.teardown()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                toast("卸载失败：${failure.describe()}")
            }
            val finished = result
            runOnUiThread {
                // A run without failures removes tekit itself; keep the UI locked until it does.
                val pendingSelfRemoval = finished != null && finished.failures.isEmpty()
                if (!pendingSelfRemoval) {
                    teardownRunning = false
                    operationRunning = false
                }
                if (!isFinishing && !isDestroyed) {
                    render()
                    if (finished != null && finished.failures.isNotEmpty()) {
                        showTeardownFailures(finished)
                    }
                }
            }
        }
    }

    private fun showTeardownFailures(result: TeardownResult) {
        val lines = result.failures.joinToString("\n") { failure ->
            "${teardownStepLabel(failure.step)}：${failure.error.code.name} ${failure.error.message}"
        }
        AlertDialog.Builder(this)
            .setTitle("teardown 未完成")
            .setMessage("以下项目失败，tekit 未被卸载，可以重试：\n$lines")
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun teardownStepLabel(step: TeardownStep): String =
        when (step) {
            TeardownStep.UNINSTALL_APPS -> "卸载托管应用"
            TeardownStep.MDM_ROWS -> "删除 MDM 应用行"
            TeardownStep.MDM_POLICY -> "移除 MDM 策略与安装白名单"
            TeardownStep.SYSTEM -> "恢复系统设置与权限"
            TeardownStep.UNINSTALL_SELF -> "卸载 tekit 自身"
        }

    private fun updatePhaseLabel(phase: UpdatePhase): String =
        when (phase) {
            UpdatePhase.IDLE -> "空闲"
            UpdatePhase.INSTALLING -> "正在安装"
            UpdatePhase.INSTALLED -> "已安装更新，等待 daemon 重启"
            UpdatePhase.COMPLETE -> "更新已完成"
            UpdatePhase.FAILED -> "更新失败"
        }

    private fun vpnStateLabel(state: VpnState): String =
        when (state) {
            VpnState.Stopped -> "已停止"
            VpnState.Starting -> "启动中"
            is VpnState.Running -> "运行中（${state.controller}）"
            is VpnState.Failed -> "失败：${state.message}"
        }

    private fun kernelReloadLabel(state: KernelReloadState): String =
        when (state) {
            KernelReloadState.Idle -> "空闲"
            KernelReloadState.Running -> "重载中"
            KernelReloadState.Succeeded -> "已重载"
            is KernelReloadState.Failed -> "失败：${state.message}"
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

    private fun addCheckBox(parent: LinearLayout, label: String): CheckBox {
        val checkBox = CheckBox(this).apply {
            text = label
            textSize = 14f
        }
        parent.addView(
            checkBox,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return checkBox
    }

    private fun addSectionTitle(parent: LinearLayout, title: String) {
        parent.addView(
            TextView(this).apply {
                text = title
                textSize = 16f
                setPadding(0, dp(12), 0, dp(8))
            },
        )
    }

    private fun plainText(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 14f
        }

    private fun appName(packageName: String): String =
        installedPackage(packageName)?.applicationInfo
            ?.let { packageManager.getApplicationLabel(it).toString() }
            ?: packageName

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
        const val REQUEST_UPDATE_APK = 1002
        const val REQUEST_VPN_CONSENT = 1003
        const val APK_MIME = "application/vnd.android.package-archive"
        const val DENSITY_STEP = 5
        const val TRIAL_SECONDS = 10
        const val TRIAL_MILLIS = TRIAL_SECONDS * 1_000L
    }
}
