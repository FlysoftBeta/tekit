# 6. SPRD 工程模式

`com.sprd.engineermode/.EngineerModeActivity` 的 `Adb shell` 页面接收空白分隔的 argv。打开该页面受
Activity 启动权限限制，普通 App 无直接启动权限。

## 6.1 页面结构与节点

| 区域 | 可识别的节点 | OEM 差异 |
| --- | --- | --- |
| Tab | `id/tab_layout` 下的 `ActionBar$Tab`，靠子 `TextView` 的文案区分 | Tab 数量随 ROM 变化。已选中的 tab 点击可能是空操作。当前页以 `Adb shell` 行可见为准。 |
| 列表 | `id/view_pager` → `android:id/list` → `id/linearLayout` → `id/relativeLayout` → `id/text_layout` | `id/linearLayout` 由多行共用。通过标题 `Adb shell` 确定目标行。右侧 `id/help_button` 是行容器的子节点。 |
| 命令页 | 输入框 `id/adb_shell_cmd1`，按钮 `id/start_btn1` | 按钮空闲时显示 `START`，运行时显示 `END`。 |

节点定位依赖客户端开启 `AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS`。无障碍服务通过
`flagReportViewIds` 配置，`UiAutomation` 连接后通过 service info 配置并读回验证。
未开启时 `getViewIdResourceName()` 返回 null，依赖 view ID 的操作不可用。
目标行声明 `clickable=true` 也可能拒绝 `ACTION_CLICK`。此时可用已识别节点的边界计算中心点。

## 6.2 页面是 argv runner，不是 shell

页面按空白切分单行输入。`$VAR`、`$(...)`、引号、反引号和分号都按字面字符传递。需要多个
argv 元素时直接用空白分隔，元素本身不能包含空白。工程模式进程对 `/data/local/tmp` 中的文件没有
读取和执行权限。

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

`TYPE_ACCESSIBILITY_OVERLAY` 是无障碍服务的窗口类型，对应服务需要声明
`BIND_ACCESSIBILITY_SERVICE`。遮罩窗口只影响显示和触摸分发。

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

带触摸能力的遮罩会接收手势事件。`FLAG_NOT_TOUCHABLE` 允许事件传给遮罩下方的窗口。
`isUserUnlocked` 表示凭据存储可用，无锁屏密码的设备也可能在它返回 `true` 时显示锁屏。
操作屏幕前通过 `KeyguardManager.isKeyguardLocked` 确认锁屏状态。

## 6.4 完成信号

- 界面自动化的 `DONE` 表示已写入命令文本、点击提交按钮并执行 Home 操作。
- `END` 表示有运行中的命令，点击它可请求停止。`START` 表示可提交。`CLEAR DATA` 与命令停止、页面重置及完成信号无关。
- 命令执行结果需要从外部获取。脚本可写状态文件，守护进程类命令可用 `pidof` 查询进程，两种等待均需超时。
- `Command result:` 区域只供页面显示。按钮文案变化只表示按钮状态变化。页面跳转以重新读取的节点树为准。

## 6.5 节点查找与文本输入

节点遍历同时限制节点数和深度，避免深列表及共享 parent 耗尽调用时间。部分 OEM 的 EditText 会截断
一次 `ACTION_SET_TEXT` 写入的文本，需要刷新节点后核对字段内容。

```kotlin
fun setTextVerified(node: AccessibilityNodeInfo, value: String): Boolean {
    repeat(3) { if (setTextExact(node, value)) return true }
    for (length in 1..value.length) {                       // 逐字加长兜底
        if (!setTextExact(node, value.substring(0, length))) return false
    }
    return true
}

private fun setTextExact(node: AccessibilityNodeInfo, value: String): Boolean {
    node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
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

`AccessibilityService` 与 `UiAutomation` 都返回 `AccessibilityNodeInfo`。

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
    val applied = UiAutomation::class.java.getMethod("getServiceInfo").invoke(automation)
        ?: return@runCatching false
    flags.getInt(applied) and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0
}.getOrDefault(false)
```

`connect`、读节点、点击、`disconnect` 必须在同一线程；用单线程执行整条流程，`disconnect` 放在
finally。`app_process` 里还要先 `Looper.prepareMainLooper()`（没有 ActivityThread）。
超时和重试由调用方负责。

## 6.7 Engineering-mode tasks and cgroups

`libprocessgroup` places a process in a `uid_<uid>/pid_<pid>` group below the process-group
hierarchy. Android 9 normally uses `/acct`, the `cpuacct` mount, and uses `/dev/memcg/apps` when
per-app memory cgroups are enabled. ActivityManager kills a process group by reading
`<hierarchy>/uid_<uid>/pid_<initial pid>/cgroup.procs`; it does not kill processes that sit
directly in the `uid_<uid>` parent.

Force-stopping the package may terminate other processes of the same package, and removing the
engineering-mode task can terminate every process in the task's `pid_<pid>` group. A process
started from the engineering-mode page inherits that group. To leave it, tekit writes its pid to
the existing `<hierarchy>/uid_<uid>/cgroup.procs` for every hierarchy in which it is in a
`pid_<pid>` group. It does not create a cgroup directory: the engineering-mode app domain has
`cgroup:file` write and `cgroup:dir` search, but no directory `add_name`/`create` permission.
Per-pid `/proc` files, including `/proc/self/cgroup` and `/proc/self/mountinfo`, carry the calling
process's own domain, so the daemon can read them to find its groups.

Remove the task only after the daemon reports that it left every `pid_<pid>` group. If the move
cannot be verified, keep the task card. On a unified cgroup v2 hierarchy the `uid_<uid>` parent can
be an internal cgroup with controllers enabled; the move remains best effort and a rejected move
leaves the task in place.

Android 9 and Android 10+ expose task operations through different Binder services; see
[Hidden API](07-hidden-api.md#73-按-sdk-选签名).
