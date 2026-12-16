# 1. 外部 ContentProvider

`ActivityThread.systemMain()` 拿到的 system Context 没有 ActivityManager 的 ProcessRecord，
`context.contentResolver` 会被拒。跨进程访问用 `IActivityManager.getContentProviderExternal`
取 `IContentProvider`：调用以 provider 宿主进程的 UID 执行，而且不需要 Context。

calling package 随调用者 uid：uid 1000 用框架包 `android`，uid 2000 必须用
`com.android.shell`；settings provider 会按调用者 uid 校验包名，`android` 属于 uid 1000。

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

`userId` 是本次打开的目标用户，句柄携带并在释放时使用同一个值。

`ProviderHandle.close()` 用打开它的 binder 释放：API 29+ 调
`removeContentProviderExternalAsUser(authority, token, userId)`，SDK < 29 调
`removeContentProviderExternal(authority, token)`。释放可重复调用（`closed` 标记）。provider
死亡时释放会抛 `RemoteException`，本地没有资源要清，直接吞掉。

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

9/10 上 `call(callingPackage, method, arg, extras)`、`call(callingPackage, authority, method, arg, extras)`；
12+ 首参是 `AttributionSource`。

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

Settings provider：authority 固定 `settings`，方法 `GET_secure / PUT_secure / GET_global / PUT_global`，
参数只有 `_user` 与 `value` 两个键。写 `null` 表示“未设置”。

settings provider 的句柄与 `_user` 传本次目标用户；`Settings.Secure` 是每用户设置，
`Settings.Global` 设备级。`_user` 是目标用户参数，与调用者 uid 无关。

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

query/insert/update/delete 在 9/11/12 上的参数个数与类型都不同（selection 从 String 进 Bundle，
12 首参换成 AttributionSource）。按类型填充比按 SDK 判断稳：OEM 会回移或漏掉个别重载。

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

返回值：`query` → `Cursor`，`insert` → `Uri`，`update` / `delete` → `Int`（`as? Int ?: 0`）。

`insert` 返回的 `Uri` 末段是 provider 自己的 `_id`，不要拿它当业务 id；单行 URI 的
update/delete 也按业务列匹配。

## 1.4 读 provider 里的文件

`openAssetFile` 4 参，首参 9/10 是 callingPackage、12+ 是 `AttributionSource`。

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

读到的字节按 OEM 外部输入处理：有大小上界，结构不符按协议错误返回，不要当成“空/未登录”。
路径与字段见 [04 §4.3](04-api-server.md#43-登录态参数来源)。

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

provider 启动慢用重试覆盖；重试时间与间隔按 provider 启动时间调整。
provider 里抛出的异常经 binder 回到调用方，调用方按平台异常类型处理。
