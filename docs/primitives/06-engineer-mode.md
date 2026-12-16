# 6. SPRD 工程模式

普通 App 起不了后台守护进程。SPRD 工程模式里有一个 **Adb shell** 页面，入口只能靠 UI 操作。
tekit 的工程模式使用路径：

| 路径 | uid | 手段 | 何时用 |
| --- | --- | --- | --- |
| App 手动 | app uid | Status 页复制直启命令并打开工程模式页面 | Primary UI 的手动启动 daemon |
| App 无障碍自动化 | app uid | `AccessibilityService`（`EngineerModeActivationService`） | 主用户 Companion 的自动激活：target 取 `Settings.Global.tekit_managed_profile_user`，条件与成功信号见 6.3 |
| bootstrap | 2000 (shell) | 系统 `UiAutomation`（反射构造） | 首次安装：self row 脚本、profile 脚本、managed daemon 直连命令 |

下文的遮罩与自动化状态机描述 App 的无障碍自动化能力。bootstrap 的页面提交和 Status 页的手动命令
不经过无障碍自动化：手动路径中，App 复制下面这条直启命令并打开工程模式，用户在 Adb shell 页面里
自行提交；bootstrap 在一次运行中会多次打开页面，分别提交 row 脚本、profile 脚本和 managed daemon
命令。Companion 的自动激活使用 `EngineerModeActivationService` 驱动同一页面。

`com.sprd.engineermode/.EngineerModeActivity` 的结构：

- tab：`HorizontalScrollView(id/tab_layout)` 下若干 `class=android.support.v7.app.ActionBar$Tab`，
  容器 `clickable=true`，文案在子 `TextView`；数量随 ROM 变，不要按位置索引。
  **不要用 `selected` 判断是否到位**：点已选中的 tab 是空操作；用“`Adb shell` 行是否可见”判断页面。
- 列表：`ViewPager(id/view_pager)` → `ListView(android:id/list)`；`Adb shell` 行是
  `LinearLayout(id/linearLayout, clickable=true)`，子树里 `LinearLayout(id/relativeLayout)` →
  `TextView(id/text_layout, "Adb shell")`；右侧 `ImageButton(id/help_button)` 是它的直接子节点。
  这个 `linearLayout` 被多行共用（`Adb shell`、`AI IP` 等），靠文案区分。
- 命令页：`id/adb_shell_cmd1`（EditText）、`id/start_btn1`（START，运行中变 END）。

**定位一律用 viewId。** `resource-id` 由客户端的
`AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS` 决定：`uiautomator dump` 打开了，裸 `UiAutomation`
默认没开（`getViewIdResourceName()` 全 null）。App 侧在 accessibility-service 配置里写
`flagReportViewIds`；shell 侧反射 `getServiceInfo/setServiceInfo` 打开，读回确认没开就失败。
开不上 viewId 时不要退化成按坐标点。

只有两处用固定文案：tab（无 id）、`Adb shell` 行（`id/linearLayout` 被多行共用）。
目标容器都是 `clickable=true`；行不一定接受 `ACTION_CLICK`，`EngineerModeNodes.activate` 会在
`click()` 返回 false 时按节点中心注入一次 tap。

## 6.1 页面是 argv runner，不是 shell

这是整条链路最重要的约束：

- 页面把输入按空白拆成 argv，**不做变量展开**；`$VAR`、`$(...)`、引号、反引号都按字面字符传；
- `;` 不是命令分隔符，`if ...; then ...; fi` 不会被当成一条 shell 命令；
- 页面把输出显示在 `Command result:` 区域，但这不是可靠的结果通道；
- 页面可能在上一条命令运行时把 `start_btn1` 显示成 `END`；`END` 只表示按钮状态，不是完成回执；
- 页面上的 `CLEAR DATA` 不是结束命令，也不是页面重置；不要把它当完成信号。

页面只提交由空白分隔的 argv，不经过 shell。需要 shell 语法时，把命令放进脚本，再把脚本路径作为
argv 提交：

```text
/system/bin/sh /sdcard/tekit/<script>.sh
```

脚本以页面进程的 uid（1000）运行。`if`、变量赋值、重定向、`grep` 都放在脚本里：

```sh
#!/system/bin/sh
exec >/sdcard/tekit/row.log 2>&1
echo started > /sdcard/tekit/row.started
# ... content query / update / insert ...
rc=$?
# ... 检查查询 ...
if grep -q app.tekit /sdcard/tekit/row-check.log; then present=yes; else present=no; fi
echo "rc=$rc present=$present" > /sdcard/tekit/row.status
```

Status 页手动入口、bootstrap 的 managed daemon 启动和 Companion 自动激活使用同一条直启命令，由
`DaemonLaunch.command` 生成，页面按 argv 直接执行，不使用脚本文件：

```text
/system/bin/env CLASSPATH=/data/app/.../base.apk /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <userId>
```

`env` 设置 CLASSPATH，`app_process` 从已安装 APK 启动 daemon；手动入口的 `userId` 是当前 App 的
用户，bootstrap 的是 managed profile 的用户，Companion 自动激活的是
`Settings.Global.tekit_managed_profile_user` marker 指定的 managed profile 用户，`sourceDir` 是
Companion 自己的已安装 APK。App 的 `DaemonCommand` 委托同一实现。命令为单行、
无引号，路径不能含空白，且不写入 `/sdcard`。

bootstrap 的 profile 页面命令是 `/system/bin/sh /sdcard/tekit/profile.sh`；脚本在 uid 1000 下启动
已安装主 APK 里的 helper：

```text
/system/bin/env CLASSPATH=<mainSourceDir> /system/bin/app_process /system/bin app.tekit.daemon.ProfileSetupMain --packages /sdcard/tekit/system-packages.txt --result /sdcard/tekit/profile.result
```

`/sdcard/tekit` 保存 bootstrap 的 `row.sh`、`profile.sh`、`system-packages.txt`、各自日志与结果文件，
以及 App 的 `logbuffer`；不要把脚本放到 `/data/local/tmp`，工程模式进程读不到那里。

## 6.2 遮罩

全屏白遮罩挡住被驱动的界面；起 activity 放在遮罩首帧之后，用户看不到闪一下。

```xml
<service android:name=".EngineerModeActivationService" android:exported="true"
    android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
    <intent-filter><action android:name="android.accessibilityservice.AccessibilityService" /></intent-filter>
    <meta-data android:name="android.accessibilityservice" android:resource="@xml/engineer_mode_accessibility" />
</service>
```

```xml
<!-- flagReportViewIds 决定 viewId 是否上报；canRetrieveWindowContent 决定能不能读别人的窗口 -->
<accessibility-service
    android:accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:accessibilityFlags="flagReportViewIds"
    android:canPerformGestures="true"
    android:canRetrieveWindowContent="true"
    android:notificationTimeout="100" />
```

```kotlin
typealias LP = WindowManager.LayoutParams

val intent = Intent().setComponent(ComponentName("com.sprd.engineermode", "com.sprd.engineermode.EngineerModeActivity"))
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

val params = LP(
    LP.MATCH_PARENT, LP.MATCH_PARENT,
    LP.TYPE_ACCESSIBILITY_OVERLAY,        // 无障碍服务专用窗口类型，免悬浮窗权限
    LP.FLAG_NOT_FOCUSABLE or LP.FLAG_LAYOUT_IN_SCREEN or LP.FLAG_LAYOUT_NO_LIMITS,
    PixelFormat.TRANSLUCENT,
)
val view = View(service).apply {
    setBackgroundColor(Color.WHITE)
    isClickable = true
    var clicks = 0
    setOnClickListener { if (++clicks >= 10) hideOverlay() }   // 手动逃生口：连点 10 次撤掉遮罩
}
service.getSystemService(WindowManager::class.java).addView(view, params)
view.post { service.startActivity(intent) }                  // 首帧之后再起 activity
```

遮罩只做视觉遮挡。App 侧要注入 tap 时先给遮罩加 `FLAG_NOT_TOUCHABLE`，手势完成/超时后恢复，
否则 tap 会被遮罩自己吃掉。

遮罩的撤除时机由前台 activity 决定：激活结束、daemon attach、失败或超时后，如果前台仍是
`com.sprd.engineermode`，先按一次 Home，再每 250ms 读 `rootInActiveWindow` 的包名；只有它不再是
工程模式包时才 `removeView`，避免 Home 生效前露出工程模式页面。5 秒内仍未退出就再按一次 Home 并
撤掉遮罩（best effort）。连点 10 次仍是立即逃生，不等待。

解锁前不启动激活：激活要操作屏幕，所以锁屏必须已划开。`isUserUnlocked` 只说明凭据存储可用：没有锁屏密码的
设备开机后、锁屏还在时它就是 `true`，要再查 `KeyguardManager.isKeyguardLocked`。
`ActivationController` 与 `EngineerModeActivationService` 在启动或检查时都会拒绝锁屏状态。

## 6.3 完成信号

`EngineerModeAutomator` 是共享的状态机，App 与 `tekit-adb` 都调同一个 `tick()`：

```kotlin
enum class Step { OPENING, DEBUG_LOG, ADB_SHELL, COMMAND, DONE, FAILED }
```

- `DONE` 只表示：命令文本已经写入、`start_btn1` 已点、已按 Home。它**不表示命令执行完成**。
- 页面从不被当成结果来源：不回读 `start_btn1` 文案判断成功，不解析 `Command result:`。
- bootstrap 的 row 完成信号是脚本自己写的 `/sdcard/tekit/row.status`：内容必须含 `rc=0` 和
  `present=yes`；`row.started` 缺失表示页面根本没执行脚本。
- bootstrap 的 profile 完成信号是 `/sdcard/tekit/profile.status` 的 `rc=0 timeout=no` 和
  `/sdcard/tekit/profile.result` 的 `userId=<id>`；`profile.started` 缺失表示页面没执行脚本，
  `rc=124 timeout=yes` 表示脚本的 120 秒等待超时并杀掉了 helper。
- bootstrap 的 managed daemon 完成信号不是页面文件：命令提交后轮询 `pidof tekit-daemon`，60 秒内
  出现进程即完成。
- App 无障碍自动化的成功信号是 `tekit-daemon` 建立 companion session 并通过 bridge attach 到主用户
  Companion（`DaemonRegistry` 收到 daemon）；该 companion session 只在 daemon 的 primary session
  建立后出现。`DONE` 只表示命令已提交，不是结果；页面也不是结果来源。一次激活从开始到 `DONE`
  有 60 秒超时。
- Companion 自动激活只在 `COMPANION` 角色中触发：App 启动后解锁、无障碍服务连接、
  `ACTION_USER_PRESENT`、daemon 死亡监听都会重新检查。它要求 `AppConfig.autoActivation` 开启、
  无障碍服务已连接、屏幕解锁、无 daemon、本 boot/package period 未尝试过、本 boot 未被主动 stop
  抑制，并且 `Settings.Global.tekit_managed_profile_user` 给出 1..99999 的 target；marker 缺失、
  非法或读取失败不自动，也不回退 user 0。`sourceDir` 是 Companion 自己的已安装 APK。没有 Companion
  或无障碍服务时，仍走 Primary 的手动工程模式命令。完整条件见
  [architecture](../architecture.md#startup-and-daemon-activation) 与
  [contracts](../contracts.md#companion-automatic-activation)。
- daemon 的 `system.stop` 在 shutdown 前把当前 `Settings.Global.BOOT_COUNT` 字符串写入
  `Settings.Global.tekit_auto_activation_suppressed_boot`；写入失败记录日志但仍 stop。
  `system.restart` 与 teardown 不写。Companion 读取当前 `BOOT_COUNT` 与该键，相等则本 boot 不自动；
  缺失、非法、不同 boot 或读取失败不抑制。主动 stop 后同 boot 不自动重启，下一 boot 恢复；手动
  直启仍可用。
- Companion session 的 generic RPC 白名单是 `system.hello` 和 `system.status`；其余 generic 方法、
  generic 文件调用、`openTaskSnapshot` 和日志流以 `PERMISSION_DENIED` 拒绝。typed companion TUN
  三个方法是白名单的显式 fd 例外：`offerCompanionTun(String token, in PFD, callback)` 只由 companion
  调，参数顺序固定 token 在前、fd 在后；`takeCompanionTun(out PFD[])` 只由 primary 调，成功 frame
  result 为 `CompanionTunTake(token)`；`withdrawCompanionTun` 两者都可调且不带 token。它们不经过
  generic dispatcher 或 exclusive gate。daemon 对同 token 的重复 offer 关闭新 duplicate 并保留
  已持有的 fd/token；不同 token 替换并关闭旧 fd。
  Companion 不推 `system.policy`、不读 `system.permissions`。managed target 下主用户的
  `system.policy`/`system.permissions`/`system.repair` 由 daemon 的 `mainEnsureEngine` 服务，由
  primary session 调用。VPN 的 profile、规则、rewriter、开关和单 core 归 Managed Primary；Companion
  是主用户里的 daemon-like role，只运行 forwarder，按主用户 always-on selection 建立主用户 TUN，
  生成 UUID token 并 offer fd 与 token，不拥有独立 VPN 配置或开关，不运行完整本地
  VPN/rewriter；core 对同 token 丢弃新 duplicate，对不同 token 替换第二个 TUN。managed target 下
  primary session 可以调用 `vpn.restore` 并作用于主用户；`MainScopedMethods` 只包含 `teardown` 和
  `update.install`。display 四个方法由 primary session 调用，target=main 选 target display，其他
  target 选主用户 display（userId 0）；真机主用户 display 的密度修改未验证。typed
  `resolveCompanionOwner` 只接受 primary session 且需要
  companion session；daemon 打开主用户 App 的 `BridgeProvider` 调 `resolveOwner`，由 uid 1000 在
  Companion 主 App 进程里用主用户 Context 的 `ConnectionOwners` 三参解析并返回 package；拒绝、无
  companion 或无结果返回 null。Managed Primary 的四参 `ConnectionOwners` 对 `companion-tun` 走这条
  通道，未安装 bridge 或 null 不回退本用户解析。双端状态合并/UI 未实现；真机 token 替换、daemon
  重连、fd 生命周期与真机跨用户路径未验证。
- bootstrap 的一次运行按 row、profile、managed daemon 的顺序多次打开页面；每次由 `withEngineeringMode`
  建立独立的 `UiAutomation` 连接，`DONE` 只表示本次命令已提交。
- 如果进入输入页时 `start_btn1` 显示 `END`，说明上一条命令还在跑：点一次结束它，再重新输入。
  不要用 `CLEAR DATA` 结束命令，也不要用 `END`/`START` 的切换推断结果。
- 每一步都重新读树纠偏：点击返回 true 不代表页面变了。

## 6.4 EngineerModeAutomator

```kotlin
class EngineerModeAutomator(
    private val source: WindowSource,
    private val command: String,
) {
    var step: Step = Step.OPENING
        private set
    var failure: String? = null
        private set

    fun tick(): Step {
        if (step == Step.DONE || step == Step.FAILED) return step
        val window = source.window() ?: return step
        val all = EngineerModeNodes.all(window)
        when (step) {
            Step.OPENING -> when {
                EngineerModeNodes.findField(all) != null -> step = Step.ADB_SHELL
                EngineerModeNodes.findRow(all) != null -> step = Step.DEBUG_LOG
                else -> activate(EngineerModeNodes.findTab(all))
            }
            Step.DEBUG_LOG -> when {
                EngineerModeNodes.findField(all) != null -> step = Step.ADB_SHELL
                activate(EngineerModeNodes.findRow(all)) -> step = Step.ADB_SHELL
                else -> activate(EngineerModeNodes.findTab(all))
            }
            Step.ADB_SHELL -> {
                val field = EngineerModeNodes.findField(all)
                val button = EngineerModeNodes.findButton(all)
                when {
                    field == null -> activate(EngineerModeNodes.findRow(all))
                    EngineerModeNodes.running(button) -> activate(button)
                    EngineerModeNodes.setTextVerified(field, command) -> step = Step.COMMAND
                    else -> Unit
                }
            }
            Step.COMMAND -> {
                val button = EngineerModeNodes.findButton(all)
                when {
                    button == null -> if (EngineerModeNodes.findRow(all) != null) step = Step.DEBUG_LOG
                    EngineerModeNodes.running(button) -> {
                        activate(button)
                        step = Step.ADB_SHELL
                    }
                    activate(button) -> {
                        if (source.pressHome()) {
                            step = Step.DONE
                        } else {
                            failure = "could not leave the engineering-mode screen"
                            step = Step.FAILED
                        }
                    }
                    else -> Unit
                }
            }
            Step.DONE, Step.FAILED -> Unit
        }
        return step
    }

    private fun activate(node: UiNode?): Boolean = EngineerModeNodes.activate(source, node)
}
```

查找与输入：

```kotlin
object EngineerModeNodes {
    private const val DEBUG_LOG_TAB = "DEBUG&LOG"
    private const val ADB_SHELL_ROW = "Adb shell"
    private const val RUNNING_LABEL = "END"

    /** 有上限的 BFS；共享 parent、深列表不能让调用方挂住。 */
    fun all(window: UiNode): List<UiNode> = sequence {
        val queue = ArrayDeque<Pair<UiNode, Int>>().apply { addLast(window to 0) }
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            yield(node)
            if (depth >= MAX_DEPTH) continue
            for (index in 0 until node.childCount) node.child(index)?.let { queue.addLast(it to depth + 1) }
        }
    }.toList()

    /** “Adb shell” 行：固定文案节点向上找到 id/linearLayout 容器（该 id 被多行共用）。 */
    fun findRow(all: List<UiNode>): UiNode? {
        val title = all.firstOrNull {
            it.viewId.orEmpty().endsWith(":id/text_layout") && it.text == ADB_SHELL_ROW
        } ?: return null
        return ancestor(title, ":id/linearLayout")
    }

    /** 所有 tab 都没有 viewId，只能 class + 子节点文案。 */
    fun findTab(all: List<UiNode>): UiNode? = all.firstOrNull { node ->
        node.className.orEmpty().endsWith("ActionBar\$Tab") &&
            children(node).any { it.text == DEBUG_LOG_TAB }
    }

    fun findField(all: List<UiNode>): UiNode? = byId(all, ":id/adb_shell_cmd1")
    fun findButton(all: List<UiNode>): UiNode? = byId(all, ":id/start_btn1")
    fun running(button: UiNode?): Boolean = button?.text == RUNNING_LABEL

    /** 输入要回读；有的 OEM EditText 一次 ACTION_SET_TEXT 只落一部分。 */
    fun setTextVerified(node: UiNode, value: String): Boolean {
        repeat(3) { if (setTextExact(node, value)) return true }
        for (length in 1..value.length) {                       // 逐字加长兜底
            if (!setTextExact(node, value.substring(0, length))) return false
        }
        return true
    }

    private fun setTextExact(node: UiNode, value: String): Boolean {
        node.focus()
        if (!node.setText(value)) return false
        node.refresh()
        return node.text.orEmpty().trim() == value.trim()
    }

    private const val MAX_NODES = 512
    private const val MAX_DEPTH = 32
}
```

## 6.5 节点适配与 UiAutomation

两边拿到的都是 `AccessibilityNodeInfo`，适配器只写一次：

```kotlin
class AccessibilityNode(private val node: AccessibilityNodeInfo) : UiNode {
    override val text get() = node.text?.toString()
    override val contentDescription get() = node.contentDescription?.toString()
    override val className get() = node.className?.toString()
    override val viewId get() = node.viewIdResourceName      // 未打开 FLAG_REPORT_VIEW_IDS 时为 null
    override val editable get() = node.isEditable
    override val clickable get() = node.isClickable
    override val selected get() = node.isSelected
    override val childCount get() = node.childCount
    override val bounds: NodeBounds?
        get() {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.isEmpty) return null
            return NodeBounds(rect.left, rect.top, rect.right, rect.bottom)
        }
    override fun child(index: Int) = node.getChild(index)?.let(::AccessibilityNode)
    override fun parent() = node.parent?.let(::AccessibilityNode)
    override fun refresh() = node.refresh()
    override fun click() = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    override fun focus() = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    override fun setText(value: String) = node.performAction(
        AccessibilityNodeInfo.ACTION_SET_TEXT,
        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) },
    )
}
```

App 侧：

```kotlin
val source = object : WindowSource {
    override fun window() = rootInActiveWindow?.let(::AccessibilityNode)
    override fun pressHome() = performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    override fun tap(x: Int, y: Int): Boolean {
        // 注入前先把遮罩设为 FLAG_NOT_TOUCHABLE，结束后恢复，见 6.2
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        return dispatchGesture(gesture, null, null)
    }
}
```

shell 侧（uid 2000，未装 App 也能用）。`android.app.UiAutomation` 是 system API，不在公开
`android.jar`；Android 9 没有 Context 构造，只能 `UiAutomation(Looper, IUiAutomationConnection)`：

```kotlin
fun createUiAutomation(): UiAutomation {
    val type = Class.forName("android.app.UiAutomation")
    val connection = Class.forName("android.app.UiAutomationConnection")
        .getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    val iface = Class.forName("android.app.IUiAutomationConnection")
    val constructor = try {
        type.getDeclaredConstructor(Looper::class.java, iface)
    } catch (_: NoSuchMethodException) {
        type.getDeclaredConstructor(Looper::class.java, iface, Int::class.javaPrimitiveType)   // 11+ 多一个 flags
    }.apply { isAccessible = true }
    val instance = if (constructor.parameterCount == 3) {
        constructor.newInstance(Looper.getMainLooper(), connection, 0)
    } else {
        constructor.newInstance(Looper.getMainLooper(), connection)
    }
    type.getMethod("connect").invoke(instance)
    return instance as UiAutomation
}

/** 必须在 connect 之后调用；返回 false 说明 viewId 不会上报，按 id 定位一定失败。 */
fun enableViewIds(automation: UiAutomation): Boolean = runCatching {
    val info = UiAutomation::class.java.getMethod("getServiceInfo").invoke(automation)
        ?: return@runCatching false
    val flags = info.javaClass.getField("flags")
    flags.setInt(info, flags.getInt(info) or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS)
    UiAutomation::class.java.getMethod("setServiceInfo", info.javaClass).invoke(automation, info)
    true
}.getOrDefault(false)
```

`tekit-adb` 的 `UiAutomationSource.connect()` 还会读回 `getServiceInfo().flags`，确认
`FLAG_REPORT_VIEW_IDS` 真的生效；没生效直接抛错，不继续点。

线程约束：`connect`、读节点、点击、`disconnect` 必须在同一线程；用单线程执行整条流程，
`disconnect` 放在 finally。`app_process` 里还要先 `Looper.prepareMainLooper()`（没有 ActivityThread）。
App 侧的无障碍服务在主线程轮询（400ms），bootstrap 在 200ms 轮询；超时和重试由调用方负责。

## 6.6 收尾：工程模式 task 与 cgroup

不要 force-stop（会连带杀别的）。当前 App 的启动、握手和 daemon attach 路径不读 `tasks.recent`，
也不调用 `tasks.remove` 清理工程模式 task；页面留在 recents。`tasks.recent` / `tasks.remove` 是
daemon 的显式方法，调用方若要移除任务，形状是：

```kotlin
for (task in daemonClient.recentTasks().tasks) {
    if (task.packageName != "com.sprd.engineermode") continue
    daemonClient.taskRemove(task.taskId)
}
```

移除 task 会杀掉它所在 cgroup 里的进程，所以只在 daemon 报告已脱离启动器的 `pid_<pid>` cgroup
（`cgroupDetached`）时才做；否则保留卡片。daemon 不可达时保持原样。
