# 6. SPRD 工程模式

普通 App 起不了后台守护进程。SPRD 工程模式里有一个 **Adb shell** 页面，入口只能靠 UI 操作。
tekit 有两条驱动路径：

| 路径 | uid | 手段 | 何时用 |
| --- | --- | --- | --- |
| App | app uid | `AccessibilityService`（`TekitAccessibilityService`） | App 已装、无障碍已开（bootstrap 安装和 Ensure 自动开启），启动 `tekit-daemon` |
| bootstrap | 2000 (shell) | 系统 `UiAutomation`（反射构造） | 装 App 之前，执行 self row 脚本 |

`com.sprd.engineermode` 是 `sharedUserId=system` 的应用，uid 随 Android 用户变化：main user
内是 1000，managed profile 内是 101000（app ID 仍是 1000）。页面提交的命令以页面进程的 uid 运行：
只有 main user 的页面进程是 uid 1000，managed profile 里是 101000。tekit-daemon 的 uid 校验区分
app ID 1000 与 Android user：user 0 的 uid 1000 正常运行；其它 user 的 app-ID-1000 进程带
`--jump-engineermode` 时调用 `IActivityManager.startActivityAsUser` 打开 user 0 的
`com.sprd.engineermode/.EngineerModeActivity` 后退出，不取实例锁、不建 bridge、不改状态；不带该
flag 的进程或其它 uid 一律拒绝并退出 1。

Android 剪贴板按用户存储，但同一个 profile group 内的用户会同步内容：managed profile 里的 App
调用 `setPrimaryClip` 后，main user 的前台应用能粘贴相同内容。源用户上的
`DISALLOW_CROSS_PROFILE_COPY_PASTE` 或目标用户上的 `DISALLOW_SHARE_INTO_MANAGED_PROFILE` 会阻止
这次同步。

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
  点击它只让页面重新接受命令，不会向上一条命令发送信号，也不会终止上一条命令的进程；

页面只提交一个绝对可执行文件加它的参数。需要在脚本里做变量、重定向、`grep` 等 shell 逻辑时
（bootstrap 的 self row 注册），提交：

```text
/system/bin/sh /sdcard/tekit/row.sh
```

`if`、变量赋值、重定向、`grep` 都放在脚本里：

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

启动 daemon 不需要 shell，直接把 `app_process` 命令行按 argv 提交。页面不做引号或变量处理，
每个 token 都是字面值，`-cp <apk>` 中的 APK 路径不能含空白：

```text
/system/bin/app_process -cp /data/app/.../base.apk /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain
```

`app_process` 把第一个非 `-` 参数（这里是 `/system/bin`，即 `cmd-dir`）之前的 `-` 参数交给
ART，`--nice-name=` 等进程选项在 `cmd-dir` 之后、类名之前。ART 的应用 classpath 只认
`-cp <path>` / `-classpath <path>` 或 `CLASSPATH` 环境变量；`-Djava.class.path=...` 只写系统
属性，不设置运行时 classpath。

末尾可带 `--replace`、`--jump-engineermode`。Main 自动激活不带选项；Companion 的激活命令是
`... DaemonMain --replace --jump-engineermode`；安装器的 daemon 替换是
`... DaemonMain --replace`。进程的 uid 决定它的动作：user 0 的 uid 1000 运行 daemon；managed
profile 的 uid 101000 带 `--jump-engineermode` 时只打开 user 0 的工程模式并退出 0，失败时记日志
并退出 1。

`/sdcard/tekit` 是 uid 1000 页面与 uid 2000 bootstrap / App 都能读写的唯一位置：bootstrap 的
`row.sh` 和它的日志、标记，以及 App 的 `logbuffer` 都在这里。daemon 的启动命令由页面 argv 直接
执行，不写脚本文件。不要把脚本放到 `/data/local/tmp`，工程模式进程读不到那里。

## 6.2 遮罩

全屏白遮罩挡住被驱动的界面；起 activity 放在遮罩首帧之后，用户看不到闪一下。
`TekitAccessibilityService` 同时承载数字健康的前台观察；数字健康只处理窗口状态变化事件，
窗口内容访问、手势注入和遮罩用于工程模式激活。

```xml
<service android:name=".TekitAccessibilityService" android:exported="true"
    android:label="@string/accessibility_service_label"
    android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
    <intent-filter><action android:name="android.accessibilityservice.AccessibilityService" /></intent-filter>
    <meta-data android:name="android.accessibilityservice" android:resource="@xml/accessibility_service" />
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
    android:description="@string/accessibility_service_description"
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

遮罩的撤除时机由前台 activity 决定：自动化结束、daemon attach、失败或超时后，如果前台仍是
`com.sprd.engineermode`，先按一次 Home，再每 250ms 读 `rootInActiveWindow` 的包名；只有它不再是
工程模式包时才 `removeView`，避免 Home 生效前露出工程模式页面。5 秒内仍未退出就再按一次 Home 并
撤掉遮罩（best effort）。连点 10 次仍是立即逃生，不等待。

解锁前不启动激活：激活要操作屏幕，锁屏会挡住工程模式页面，所以锁屏必须已划开。
`isUserUnlocked` 只说明凭据存储可用：没有锁屏密码的
设备开机后、锁屏还在时它就是 `true`，要再查 `KeyguardManager.isKeyguardLocked`。
`ActivationController` 的交互路径直接拒绝并提示，自动路径在 `ACTION_USER_PRESENT` 时再判断一次。这个广播由 SystemUI 发出，
Android 13 以前用 `RECEIVER_NOT_EXPORTED` 注册会收不到，要用 `RECEIVER_EXPORTED`（它是受保护广播，其他应用发不了）。

## 6.3 完成信号

`EngineerModeAutomator` 是共享的状态机，App 与 `tekit-adb` 都调同一个 `tick()`：

```kotlin
enum class Step { OPENING, DEBUG_LOG, ADB_SHELL, COMMAND, DONE, FAILED }
```

- `DONE` 只表示：命令文本已经写入、`start_btn1` 已点、已按 Home。它**不表示命令执行完成**。
- 页面从不被当成结果来源：不回读 `start_btn1` 文案判断成功，不解析 `Command result:`。
- bootstrap 的完成信号是脚本自己写的 `/sdcard/tekit/row.status`：内容必须含 `rc=0` 和
  `present=yes`；`row.started` 缺失表示页面根本没执行脚本。
- 安装器 daemon 替换的完成信号是 daemon 进程 PID 集合变化：旧 PID 都不在且出现新的 daemon
  PID，40 秒超时。
- App 激活的完成信号是 `tekit-daemon` 通过 bridge attach 上来；`DONE` 之后还要等
  `DaemonRegistry`。60 秒超时，期间 daemon 没 attach 就是失败。
- 如果进入输入页时 `start_btn1` 显示 `END`，点一次只让页面重新接受命令；它不会结束上一条命令，
  也不会向该进程发送信号。页面背后的命令可能继续运行，不要依赖这次点击做清理。
  不要用 `END`/`START` 的切换推断结果。
- daemon 自身在启动时 `setsid` 并脱离 launcher 的 cgroup，页面状态与 daemon 的生命周期无关。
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

## 6.6 收尾：用 recents 关掉工程模式

不要 force-stop（会连带杀别的）。daemon 握手成功后，App 读 `tasks.recent`，找到该包的 task，
调 `tasks.remove` —— 等价于划掉卡片：

```kotlin
for (task in daemonClient.recentTasks().tasks) {
    if (task.packageName != "com.sprd.engineermode") continue
    daemonClient.taskRemove(task.taskId)
}
```

移除 task 会杀掉它所在 cgroup 里的进程，所以只在 daemon 报告已脱离启动器的 `pid_<pid>` cgroup
（`cgroupDetached`）时才做；否则保留卡片。这是 best effort：daemon 不可达时保持原样，不让握手失败。App 激活期间遮罩还在时也可以先按 Home，
让用户回到原界面，再在后台清 recents。
