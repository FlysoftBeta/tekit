# 6. SPRD 工程模式

`com.sprd.engineermode/.EngineerModeActivity` 的 Adb shell 页面能执行命令，但页面是 **argv runner**，
不是 shell。普通 App 不能直接起这个页面。

## 6.1 页面结构与节点

- tab：`HorizontalScrollView(id/tab_layout)` 下若干 `class=android.support.v7.app.ActionBar$Tab`，
  容器 `clickable=true`，文案在子 `TextView`；数量随 ROM 变，不要按位置索引。
  **不要用 `selected` 判断是否到位**：点已选中的 tab 是空操作；用“`Adb shell` 行是否可见”判断页面。
- 列表：`ViewPager(id/view_pager)` → `ListView(android:id/list)`；`Adb shell` 行是
  `LinearLayout(id/linearLayout, clickable=true)`，子树里 `LinearLayout(id/relativeLayout)` →
  `TextView(id/text_layout, "Adb shell")`；右侧 `ImageButton(id/help_button)` 是它的直接子节点。
  这个 `linearLayout` 被多行共用（`Adb shell`、`AI IP` 等），靠文案区分。
- 命令页：`id/adb_shell_cmd1`（EditText）、`id/start_btn1`（START，运行中变 END）。
- 只有两处用固定文案：tab（无 id）、`Adb shell` 行（`id/linearLayout` 被多行共用）。
- 目标容器都是 `clickable=true`；行不一定接受 `ACTION_CLICK`，点击返回 false 时按节点中心注入一次 tap。

**定位一律用 viewId。** `resource-id` 由客户端的
`AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS` 决定：`uiautomator dump` 打开了，裸 `UiAutomation`
默认没开（`getViewIdResourceName()` 全 null）。App 侧在 accessibility-service 配置里写
`flagReportViewIds`；shell 侧反射 `getServiceInfo/setServiceInfo` 打开，读回确认没开就失败。
开不上 viewId 时不要退化成按坐标点。

## 6.2 页面是 argv runner，不是 shell

- 页面把输入按空白拆成 argv，**不做变量展开**；`$VAR`、`$(...)`、引号、反引号都按字面字符传；
- `;` 不是命令分隔符，`if ...; then ...; fi` 不会被当成一条 shell 命令；
- 页面把输出显示在 `Command result:` 区域，但这不是可靠的结果通道；
- 页面可能在上一条命令运行时把 `start_btn1` 显示成 `END`；`END` 只表示按钮状态，不是完成回执；
- 页面上的 `CLEAR DATA` 不是结束命令，也不是页面重置；不要把它当完成信号。
- 工程模式进程读不到 `/data/local/tmp`，也不能执行那里的自备文件。

页面只提交由空白分隔的 argv，不经过 shell。需要 shell 语法时，把命令放进脚本（放在工程模式进程
可读的位置），再把脚本路径作为 argv 提交：

```text
/system/bin/sh /sdcard/example.sh
```

脚本以页面进程的 uid（1000）运行。`if`、变量赋值、重定向、`grep` 都放在脚本里：

```sh
#!/system/bin/sh
exec >/sdcard/example.log 2>&1
echo started > /sdcard/example.started
# ... 命令 ...
rc=$?
echo "rc=$rc" > /sdcard/example.status
```

页面也可按 argv 直接启动 `app_process`，用 `env CLASSPATH` 指向已安装 APK 来加载 dex：

```text
/system/bin/env CLASSPATH=/data/app/.../base.apk /system/bin/app_process /system/bin --nice-name=<process> <entry-class> <args>
```

命令为单行、无引号，路径不能含空白。

## 6.3 遮罩

全屏白遮罩挡住被驱动的界面；起 activity 放在遮罩首帧之后，用户看不到闪一下。

```xml
<service android:name=".AccessibilityService" android:exported="true"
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
val view = View(service).apply { setBackgroundColor(Color.WHITE) }
service.getSystemService(WindowManager::class.java).addView(view, params)
view.post { service.startActivity(intent) }                  // 首帧之后再起 activity
```

遮罩只做视觉遮挡。App 侧要注入 tap 时先给遮罩加 `FLAG_NOT_TOUCHABLE`，手势完成/超时后恢复，
否则 tap 会被遮罩自己吃掉。

解锁前不启动自动化：操作屏幕前锁屏必须已划开。`isUserUnlocked` 只说明凭据存储可用：没有锁屏密码的
设备开机后、锁屏还在时它就是 `true`，要再查 `KeyguardManager.isKeyguardLocked`。

## 6.4 完成信号

- 自动化里的 `DONE` 只表示：命令文本已经写入、`start_btn1` 已点、已按 Home。它**不表示命令执行完成**。
- 页面从不被当成结果来源：不回读 `start_btn1` 文案判断成功，不解析 `Command result:`。
- 外部完成信号由脚本或调用方自己产生：脚本写状态文件，调用方读文件；守护进程类命令轮询 `pidof`；
  所有等待都要有界。`end`/`start` 文案不是完成回执，`CLEAR DATA` 不是结束命令。
- 如果进入输入页时 `start_btn1` 显示 `END`，说明上一条命令还在跑：点一次结束它，再重新输入。
  不要用 `CLEAR DATA` 结束命令，也不要用 `END`/`START` 的切换推断结果。
- 每一步都重新读树纠偏：点击返回 true 不代表页面变了。

## 6.5 节点查找与文本输入

- 节点遍历要有界（最大节点数与深度），共享 parent、深列表不能让调用方挂住。
- `Adb shell` 行：固定文案节点向上找到 `id/linearLayout` 容器（该 id 被多行共用）。
- tab 没有 viewId，只能按 class + 子节点文案定位。
- 输入要回读；有的 OEM EditText 一次 `ACTION_SET_TEXT` 只落一部分：

```kotlin
fun setTextVerified(node: AccessibilityNodeInfo, value: String): Boolean {
    repeat(3) { if (setTextExact(node, value)) return true }
    for (length in 1..value.length) {                       // 逐字加长兜底
        if (!setTextExact(node, value.substring(0, length))) return false
    }
    return true
}

private fun setTextExact(node: AccessibilityNodeInfo, value: String): Boolean {
    if (!node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return false
    if (!node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            },
        )) return false
    node.refresh()
    return node.text?.toString().orEmpty().trim() == value.trim()
}
```

## 6.6 节点适配与 UiAutomation

两边拿到的都是 `AccessibilityNodeInfo`，适配器只写一次；必须区分 `getViewIdResourceName()` 在未打开
`FLAG_REPORT_VIEW_IDS` 时为 null。

```kotlin
class AccessibilityNode(private val node: AccessibilityNodeInfo) {
    val text get() = node.text?.toString()
    val className get() = node.className?.toString()
    val viewId get() = node.viewIdResourceName
    val childCount get() = node.childCount
    fun child(index: Int) = node.getChild(index)?.let(::AccessibilityNode)
    fun refresh() = node.refresh()
    fun click() = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    fun setText(value: String) = node.performAction(
        AccessibilityNodeInfo.ACTION_SET_TEXT,
        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) },
    )
}
```

App 侧用 `AccessibilityService` 的 `rootInActiveWindow`、`performGlobalAction(GLOBAL_ACTION_HOME)` 与
`dispatchGesture` 注入 tap。

shell 侧（uid 2000，未装 App 也能用）：`android.app.UiAutomation` 是 system API，不在公开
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

`connect`、读节点、点击、`disconnect` 必须在同一线程；用单线程执行整条流程，`disconnect` 放在
finally。`app_process` 里还要先 `Looper.prepareMainLooper()`（没有 ActivityThread）。
超时和重试由调用方负责。

## 6.7 工程模式 task 与 cgroup

不要 force-stop（会连带杀别的进程）。移除 task 会杀掉它所在 cgroup 里的进程，所以只在任务所在
cgroup 已脱离启动器（`pid_<pid>` cgroup 不属于启动器）时才做；否则保留卡片。调用方不可达时
保持原样。Android 9 的 task 操作在 `IActivityManager`，10+ 在 `IActivityTaskManager`（见
[07 §7.3](07-hidden-api.md#73-按-sdk-选签名)）。
