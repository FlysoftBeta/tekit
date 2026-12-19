# 1. 外部 ContentProvider

`IActivityManager.getContentProviderExternal` 接收 authority、目标用户和引用 token，返回包含
`IContentProvider` Binder 的句柄。它适用于通过 `ActivityThread.systemMain()` 取得 system Context 的
进程。这类进程缺少 ActivityManager 的 `ProcessRecord`，无法按普通应用的 `ContentResolver` 路径取得句柄。

Provider 在宿主进程中处理请求，权限和归因检查依据 Binder 调用者身份。Settings Provider 校验调用包名与
UID 的对应关系。UID 1000 的调用使用 `android`，UID 2000 的调用使用 `com.android.shell`。

## 1.1 取句柄（带重试）

```kotlin
private const val CALLING_PACKAGE = "android"   // uid 1000 的 attribution/tag

fun openProvider(authority: String, userId: Int): ProviderHandle {
    val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        ?: throw IllegalStateException("activity manager is unavailable")
    val deadline = SystemClock.uptimeMillis() + 2_000
    while (true) {
        val token = Binder()
        val holder = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.getContentProviderExternal(authority, userId, token, CALLING_PACKAGE)
            } else {
                am.getContentProviderExternal(authority, userId, token)
            }
        } catch (failure: RemoteException) {
            throw IllegalStateException("cannot open $authority", failure)
        }
        val provider = holder?.provider
        if (provider != null) return ProviderHandle(am, authority, token, userId, provider)
        // Provider 可能还在启动，周期重试；SecurityException 直接向上抛
        if (SystemClock.uptimeMillis() >= deadline) {
            throw IllegalStateException("provider $authority unavailable")
        }
        SystemClock.sleep(200)
    }
}
```

`userId` 指明目标用户。释放引用使用打开时的 authority 和 token。API 29 起调用
`removeContentProviderExternalAsUser(authority, token, userId)`，并传入原目标用户。API 28 使用
`removeContentProviderExternal(authority, token)`。示例使用 `closed` 标记实现幂等关闭，释放时的
`RemoteException` 表示远端已不可达。

```kotlin
fun <T> withProvider(authority: String, userId: Int, block: (IContentProvider) -> T): T {
    val handle = openProvider(authority, userId)
    return try {
        block(handle.provider)
    } finally {
        handle.close()
    }
}
```

## 1.2 call()：Settings 这类 Binder 服务态 provider

API 31 起使用 `call(attributionSource, authority, method, arg, extras)`。使用包名归因的设备有四参数
`call(callingPackage, method, arg, extras)` 和带 authority 的五参数形式。调用返回可空的 `Bundle`。

```kotlin
fun call(provider: IContentProvider, authority: String, method: String, arg: String?, extras: Bundle?): Bundle? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val source = attributionSource(CALLING_PACKAGE)
        val m = provider.javaClass.methods.firstOrNull {
            it.name == "call" && it.parameterTypes.size == 5 &&
                it.parameterTypes[0].name == "android.content.AttributionSource"
        } ?: throw IllegalStateException("call(AttributionSource,…) is unavailable")
        return m.invoke(provider, source, authority, method, arg, extras) as Bundle?
    }
    return try {
        provider.call(CALLING_PACKAGE, authority, method, arg, extras)
    } catch (_: NoSuchMethodError) {
        provider.call(CALLING_PACKAGE, method, arg, extras)
    }
}

/** android.content.AttributionSource.Builder(uid).setPackageName(pkg).build() */
fun attributionSource(pkg: String): Any {
    val builder = Class.forName("android.content.AttributionSource\$Builder")
    val instance = builder.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
    builder.getMethod("setPackageName", String::class.java).invoke(instance, pkg)
    return builder.getMethod("build").invoke(instance)!!
}
```

Settings Provider 的 authority 为 `settings`。设置名通过 `arg` 传递，`extras` 中的 `_user` 为
`Int`，指向目标用户。GET 从返回 `Bundle` 的 `value` 读取字符串，PUT 在 `extras` 中传 `value`，
可传 `null` 表示未设置。

`GET_secure` / `PUT_secure` 访问每用户的 `Settings.Secure`。`GET_global` / `PUT_global` 访问
设备共享的 `Settings.Global`。Provider 句柄和 `_user` 使用同一目标用户，Binder UID 由调用进程决定。

```kotlin
fun getGlobal(key: String, userId: Int): String? = withProvider("settings", userId) { p ->
    call(p, "settings", "GET_global", key, Bundle().apply { putInt("_user", userId) })?.getString("value")
}

fun putGlobal(key: String, value: String?, userId: Int) = withProvider("settings", userId) { p ->
    call(p, "settings", "PUT_global", key, Bundle().apply {
        putInt("_user", userId)
        putString("value", value)
    })
}
```

## 1.3 CRUD：按参数类型选重载

Android 9、11、12 的 `query` / `insert` / `update` / `delete` 存在不同的参数个数和类型。筛选条件可
作为独立的 `String` 与 `String[]` 参数，或放入 `Bundle`。Android 12 起首参使用 `AttributionSource`。
OEM 可回移或省略重载，按设备暴露的实际签名填充参数。

```kotlin
class Args(
    val values: ContentValues? = null,
    val projection: Array<String>? = null,
    val selection: String? = null,
    val selectionArgs: Array<String>? = null,
)

private val STRINGS = Array<String>::class.java

fun invoke(provider: IContentProvider, uri: Uri, method: String, args: Args): Any? {
    val hasValues = args.values != null
    val candidate = provider.javaClass.methods
        .filter { it.name == method && it.parameterTypes.any { t -> t == ContentValues::class.java } == hasValues }
        .firstOrNull { supported(it.parameterTypes) }
        ?: throw IllegalStateException("no $method on this provider")
    val types = candidate.parameterTypes
    val inBundle = types.contains(Bundle::class.java)
    // 9 的 query 有两个数组（projection、selectionArgs），其余只有一个
    val arrays = when {
        types.count { it == STRINGS } == 2 -> listOf(args.projection, args.selectionArgs)
        method == "query" -> listOf(args.projection)
        else -> listOf(args.selectionArgs)
    }
    var nextArray = 0
    var selectionPassed = false
    val values = types.mapIndexed { index, type ->
        when (type) {
            ContentValues::class.java -> args.values
            Uri::class.java -> uri
            STRINGS -> arrays.getOrNull(nextArray++)
            Bundle::class.java -> if (args.selection == null) null else Bundle().apply {
                putString("android:query-arg-sql-selection", args.selection)
                putStringArray("android:query-arg-sql-selection-args", args.selectionArgs)
            }
            String::class.java -> when {
                index == 0 -> CALLING_PACKAGE
                inBundle || selectionPassed -> null
                else -> args.selection.also { selectionPassed = true }
            }
            else -> when (type.name) {
                "android.content.AttributionSource" -> attributionSource(CALLING_PACKAGE)
                "android.os.ICancellationSignal" -> null
                else -> throw IllegalStateException("unexpected ${type.name}")
            }
        }
    }.toTypedArray()
    return try {
        candidate.invoke(provider, *values)
    } catch (failure: InvocationTargetException) {
        throw failure.targetException ?: failure
    }
}

private fun supported(types: Array<Class<*>>): Boolean = types.all {
    it == ContentValues::class.java || it == Uri::class.java || it == STRINGS ||
        it == Bundle::class.java || it == String::class.java ||
        it.name == "android.content.AttributionSource" || it.name == "android.os.ICancellationSignal"
}
```

`query` 返回 `Cursor`，读取完毕后关闭。`insert` 返回 `Uri`。`update` / `delete` 返回命中行数
`Int`，示例可用 `as? Int ?: 0` 处理空结果。MDM Provider 的 `insert` 返回 URI 以数据库 `_id`
结尾，业务行按 [MDM 接口](02-mdmservice.md) 指定的列匹配。

## 1.4 读 provider 里的文件

四参数 `openAssetFile` 接收调用归因、文件 URI、打开模式和取消信号。Android 9/10 的归因为包名，
Android 12 起为 `AttributionSource`。`"r"` 请求只读描述符，取消信号可传 `null`。

```kotlin
fun openAsset(provider: IContentProvider, uri: Uri): AssetFileDescriptor {
    val m = provider.javaClass.methods.firstOrNull {
        it.name == "openAssetFile" && it.parameterTypes.size == 4 &&
            (it.parameterTypes[0] == String::class.java ||
                it.parameterTypes[0].name == "android.content.AttributionSource")
    } ?: throw IllegalStateException("no openAssetFile")
    val caller = if (m.parameterTypes[0] == String::class.java) {
        CALLING_PACKAGE
    } else {
        attributionSource(CALLING_PACKAGE)
    }
    return m.invoke(provider, caller, uri, "r", null) as? AssetFileDescriptor
        ?: throw IllegalStateException("file absent: $uri")
}
```

读取结束后关闭描述符。调用者按协议限制输入大小并校验结构，区分数据缺失和格式错误。
文件路径和结构见 [登录态参数来源](04-api-server.md#43-登录态参数来源)。

## 1.5 平台异常

| 抛出 | 平台含义 |
| --- | --- |
| `SecurityException` | 权限/签名/包名不符，或 provider 拒绝调用者 |
| `RemoteException` | provider 进程结束或 binder 不可达 |
| `FileNotFoundException` | 文件不存在 |
| `InvocationTargetException` | provider 内部抛出的异常被包装，必须先 unwrap |
| `IllegalArgumentException` | 参数形状不对 |
| `ReflectiveOperationException` / `LinkageError` | 反射失败、桩签名与设备不符 |
| `RuntimeException` | provider 或调用层其他错误 |

启动中的 Provider 可能暂时返回空句柄，可在期限内重试。权限拒绝与 Binder 失败直接按异常类型处理。
